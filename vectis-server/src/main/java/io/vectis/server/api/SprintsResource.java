// SPDX-License-Identifier: Apache-2.0
package io.vectis.server.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.smallrye.mutiny.Uni;
import io.vectis.command.CompleteSprint;
import io.vectis.command.CreateSprint;
import io.vectis.command.ScopeItem;
import io.vectis.command.SprintCommands;
import io.vectis.command.StartSprint;
import io.vectis.persistence.PlacedItem;
import io.vectis.persistence.SprintRepository;
import io.vectis.persistence.WorkspaceRepository;
import io.vectis.server.api.WorkspacesResource.ItemView;
import io.vectis.server.api.WorkspacesResource.SprintView;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import java.util.Set;

/**
 * The sprints of a workspace: read one, and create, start and complete them and change their scope.
 * Every write goes through the command layer ({@link SprintCommands}, ADR-VEC-04 D8) and follows the
 * {@code /api/v1} conventions (ADR-VEC-05): a sprint is named by its key, a refusal is a problem
 * document, a sprint whose state does not allow the write is a 409, and a write to a workspace
 * bound to a backlog source is a 409 as well. A scope change is a change to the item, so it takes
 * the item's version as {@code If-Match} and answers the item with its new ETag. The list of a
 * workspace's sprints is {@link WorkspacesResource#sprints}.
 *
 * <p>Each write records its origin as an item write does ({@link ItemsResource}).
 */
@Path("/api/v1/workspaces/{key}/sprints")
@Produces(MediaType.APPLICATION_JSON)
public class SprintsResource {

    private static final Set<String> CREATE = Set.of("name", "board", "goal", "start", "end");
    private static final Set<String> COMPLETE = Set.of("moveTo");

    private final SprintCommands commands;
    private final WorkspaceRepository workspaces;
    private final SprintRepository sprints;
    private final ObjectMapper json;

    public SprintsResource(SprintCommands commands, WorkspaceRepository workspaces, SprintRepository sprints,
                           ObjectMapper json) {
        this.commands = commands;
        this.workspaces = workspaces;
        this.sprints = sprints;
        this.json = json;
    }

    /** The sprint, as the list of the workspace's sprints shows it. */
    @GET
    @Path("/{sprint}")
    public Uni<SprintView> get(@PathParam("key") String key, @PathParam("sprint") String sprint) {
        return workspaces.findSummary(key)
                .map(found -> found.orElseThrow(() -> ProblemException.notFound("workspace " + key + " does not exist")))
                .chain(ws -> sprints.findSummary(ws.id(), sprint))
                .map(found -> found.orElseThrow(() -> ProblemException.notFound("workspace " + key + " has no sprint "
                        + sprint)))
                .map(SprintView::of);
    }

    /**
     * Creates a planned sprint from {@code {name?, board?, goal?, start?, end?}}, its key minted as
     * {@code <workspace key>-S<n>}: 201, with the sprint and its {@code Location}.
     */
    @POST
    public Uni<Response> create(@PathParam("key") String key, @HeaderParam(HttpHeaders.CONTENT_TYPE) String type,
                                @HeaderParam(ItemsResource.ORIGIN_HEADER) String origin, String body,
                                @Context UriInfo uri) {
        ObjectNode request = ItemRequests.object(json, type, body, CREATE);
        CreateSprint command = new CreateSprint(key, text(request, "board"), text(request, "name"),
                text(request, "goal"), ItemRequests.date(request, "start"), ItemRequests.date(request, "end"),
                ItemsResource.origin(origin));
        return commands.create(command)
                .map(created -> Response.created(uri.getAbsolutePathBuilder().path(created.key()).build())
                        .entity(SprintView.of(created)).build());
    }

    /** Starts the planned sprint: 200, with the sprint. */
    @POST
    @Path("/{sprint}/start")
    public Uni<SprintView> start(@PathParam("key") String key, @PathParam("sprint") String sprint,
                                 @HeaderParam(ItemsResource.ORIGIN_HEADER) String origin) {
        return commands.start(new StartSprint(key, sprint, ItemsResource.origin(origin))).map(SprintView::of);
    }

    /**
     * Completes the active sprint, from an optional {@code {moveTo?}}: its unfinished items go to the
     * open sprint {@code moveTo} names, or to the backlog without one. 200, with the sprint.
     */
    @POST
    @Path("/{sprint}/complete")
    public Uni<SprintView> complete(@PathParam("key") String key, @PathParam("sprint") String sprint,
                                    @HeaderParam(HttpHeaders.CONTENT_TYPE) String type,
                                    @HeaderParam(ItemsResource.ORIGIN_HEADER) String origin, String body) {
        String moveTo = body == null || body.isBlank() ? null : text(ItemRequests.object(json, type, body, COMPLETE),
                "moveTo");
        return commands.complete(new CompleteSprint(key, sprint, moveTo, ItemsResource.origin(origin)))
                .map(SprintView::of);
    }

    /** Puts the item in the sprint: 200, with the item and its ETag. */
    @PUT
    @Path("/{sprint}/items/{item}")
    public Uni<Response> add(@PathParam("key") String key, @PathParam("sprint") String sprint,
                             @PathParam("item") String item, @HeaderParam(HttpHeaders.IF_MATCH) String ifMatch,
                             @HeaderParam(ItemsResource.ORIGIN_HEADER) String origin) {
        return scope(new ScopeItem(key, sprint, item, ItemRequests.version(ifMatch), true, ItemsResource.origin(origin)));
    }

    /** Takes the item out of the sprint, to the backlog: 200, with the item and its ETag. */
    @DELETE
    @Path("/{sprint}/items/{item}")
    public Uni<Response> remove(@PathParam("key") String key, @PathParam("sprint") String sprint,
                                @PathParam("item") String item, @HeaderParam(HttpHeaders.IF_MATCH) String ifMatch,
                                @HeaderParam(ItemsResource.ORIGIN_HEADER) String origin) {
        return scope(new ScopeItem(key, sprint, item, ItemRequests.version(ifMatch), false,
                ItemsResource.origin(origin)));
    }

    private Uni<Response> scope(ScopeItem command) {
        return commands.scope(command).map(SprintsResource::item);
    }

    private static Response item(PlacedItem placed) {
        return Response.ok(ItemView.of(placed)).tag(new EntityTag(Long.toString(placed.item().version()))).build();
    }

    /** The text member {@code name}; null if the body leaves it out or sends null. */
    private static String text(ObjectNode request, String name) {
        return request.hasNonNull(name) ? ItemRequests.text(request, name) : null;
    }
}
