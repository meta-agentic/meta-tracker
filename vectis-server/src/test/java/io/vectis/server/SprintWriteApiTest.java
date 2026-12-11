// SPDX-License-Identifier: Apache-2.0
package io.vectis.server;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import io.vectis.domain.TimeOrderedId;
import io.vectis.server.api.SprintsResource;
import io.vertx.core.json.JsonObject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The sprint writes of {@code /api/v1} against PostgreSQL 18, through the command layer: create,
 * start, complete and the scope of a sprint, each status of ADR-VEC-05 for each write, the events
 * each appends, the unfinished items a completion moves, and the refusal of every sprint write on a
 * workspace bound to a backlog source.
 */
@QuarkusTest
@TestProfile(ApiTestProfile.class)
@QuarkusTestResource(value = DatabaseResource.class, restrictToAnnotatedClass = true)
class SprintWriteApiTest {

    private static final String PROBLEM = "application/problem+json";
    private static final AtomicInteger SEQ = new AtomicInteger();

    /** The scrum@1 projection: key, name, on the board. */
    private static final List<List<Object>> SCRUM_COLUMNS = List.of(
            List.of("backlog", "Backlog", true), List.of("todo", "To Do", true),
            List.of("in-progress", "In Progress", true), List.of("in-review", "In Review", true),
            List.of("done", "Done", true), List.of("no-go", "No Go", false));

    /**
     * Each sprint write, sent well formed against a workspace that holds a planned and an active
     * sprint on its first board and a planned sprint on its second.
     */
    enum Write {
        CREATE(201) {
            Response send(Seeded ws) {
                return json().body("{\"name\": \"New\"}").post(sprintsPath(ws.key()));
            }
        },
        START(200) {
            Response send(Seeded ws) {
                return given().post(sprintPath(ws.key(), ws.elsewhere()) + "/start");
            }
        },
        COMPLETE(200) {
            Response send(Seeded ws) {
                return given().post(sprintPath(ws.key(), ws.active()) + "/complete");
            }
        },
        ADD(200) {
            Response send(Seeded ws) {
                return given().header("If-Match", "\"1\"").put(sprintPath(ws.key(), ws.planned()) + "/items/"
                        + ws.item());
            }
        },
        REMOVE(200) {
            Response send(Seeded ws) {
                return given().header("If-Match", "\"2\"").delete(sprintPath(ws.key(), ws.active()) + "/items/"
                        + ws.scoped());
            }
        };

        final int success;

        Write(int success) {
            this.success = success;
        }

        abstract Response send(Seeded ws);
    }

    // --- GET .../sprints/{sprint} --------------------------------------------------------------

    @Test
    void aCreatedSprintReadsBackByItsKey() {
        Seeded ws = workspace();
        String sprint = create(ws, "Read back");
        given().get(sprintPath(ws.key(), sprint)).then().statusCode(200)
                .body("key", equalTo(sprint))
                .body("name", equalTo("Read back"))
                .body("state", equalTo("FUTURE"));
    }

    @Test
    void anUnknownSprintIsA404() {
        Seeded ws = workspace();
        problem(given().get(sprintPath(ws.key(), ws.key() + "-S404")), 404)
                .body("detail", equalTo("workspace " + ws.key() + " has no sprint " + ws.key() + "-S404"));
    }

    @Test
    void aSprintOfAnotherWorkspaceIsNotReadThroughThisOne() {
        Seeded mine = workspace();
        Seeded other = workspace();
        problem(given().get(sprintPath(other.key(), create(mine, "Mine"))), 404);
    }

    @Test
    void aCreatedSprintIsListedWithTheWorkspacesSprints() {
        Seeded ws = workspace();
        String sprint = create(ws, "Listed");
        given().get(sprintsPath(ws.key())).then().statusCode(200).body("key", contains(sprint));
    }

    @Test
    void aCreatedSprintFiltersTheItemList() {
        Seeded ws = workspace();
        String sprint = create(ws, "Filter");
        item(ws, ws.key() + "-1", "todo");
        item(ws, ws.key() + "-2", "todo");
        add(ws, sprint, ws.key() + "-2", 1);
        given().get("/api/v1/workspaces/" + ws.key() + "/items?sprint=" + sprint).then().statusCode(200)
                .body("items.key", contains(ws.key() + "-2"));
    }

    // --- POST .../sprints ----------------------------------------------------------------------

    @Test
    void createAnswers201WithTheSprintAndItsLocation() {
        Seeded ws = workspace();
        json().body("{\"name\": \"First\"}").post(sprintsPath(ws.key())).then().statusCode(201)
                .header("Location", endsWith(sprintPath(ws.key(), ws.key() + "-S1")))
                .body("key", equalTo(ws.key() + "-S1"))
                .body("state", equalTo("FUTURE"));
    }

    @Test
    void theNextSprintTakesTheNextNumber() {
        Seeded ws = workspace();
        create(ws, "First");
        assertEquals(ws.key() + "-S2", create(ws, "Second"));
    }

    @Test
    void aSprintCreatedWithoutANameIsNamedByItsKey() {
        Seeded ws = workspace();
        json().body("{}").post(sprintsPath(ws.key())).then().statusCode(201).body("name", equalTo(ws.key() + "-S1"));
    }

    @Test
    void createKeepsTheGoalAndThePlannedDays() {
        Seeded ws = workspace();
        json().body("{\"goal\": \"Ship it\", \"start\": \"2026-12-14\", \"end\": \"2026-12-27\"}")
                .post(sprintsPath(ws.key())).then().statusCode(201)
                .body("goal", equalTo("Ship it"))
                .body("start", equalTo("2026-12-14"))
                .body("end", equalTo("2026-12-27"));
    }

    @Test
    void createAppendsSprintCreatedTaggedWithTheOrigin() {
        Seeded ws = workspace();
        json().header("Vectis-Origin", "tab-7f3a").body("{\"name\": \"Evented\"}").post(sprintsPath(ws.key()))
                .then().statusCode(201);
        JsonObject event = events(ws).getLast();
        assertEquals(List.of("sprint.created", "tab-7f3a", ws.key() + "-S1"), List.of(event.getString("type"),
                event.getString("origin"), event.getJsonObject("sprint").getString("key")));
    }

    @Test
    void aCreateInAnUnknownWorkspaceIsA404() {
        problem(json().body("{}").post(sprintsPath("NOPE")), 404)
                .body("detail", equalTo("workspace NOPE does not exist"));
    }

    static Stream<Arguments> brokenRules() {
        return Stream.of(
                Arguments.of("{\"name\": \" \"}", "name", "required"),
                Arguments.of("{\"name\": \"" + "n".repeat(201) + "\"}", "name", "tooLong"),
                Arguments.of("{\"goal\": \"" + "g".repeat(2001) + "\"}", "goal", "tooLong"),
                Arguments.of("{\"start\": \"2026-12-27\", \"end\": \"2026-12-14\"}", "end", null),
                Arguments.of("{\"board\": \"NOWHERE\"}", "board", null));
    }

    @ParameterizedTest
    @MethodSource("brokenRules")
    void aCreateThatBreaksARuleIsA422NamingTheField(String body, String field, String code) {
        Seeded ws = workspace();
        problem(json().body(body).post(sprintsPath(ws.key())), 422)
                .body("violations.field", contains(field))
                .body("violations[0].code", code == null ? nullValue() : equalTo(code));
        assertEquals(List.of(), events(ws));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"start\": \"next monday\"}", "{\"name\": 7}", "{\"colour\": \"red\"}", "[]"})
    void aMalformedCreateIsA400(String body) {
        Seeded ws = workspace();
        problem(json().body(body).post(sprintsPath(ws.key())), 400);
    }

    // --- POST .../sprints/{sprint}/start -------------------------------------------------------

    @Test
    void startAnswers200WithTheActiveSprint() {
        Seeded ws = workspace();
        String sprint = create(ws, "Go");
        given().post(sprintPath(ws.key(), sprint) + "/start").then().statusCode(200)
                .body("key", equalTo(sprint))
                .body("state", equalTo("ACTIVE"));
    }

    @Test
    void startAppendsSprintStarted() {
        Seeded ws = workspace();
        start(ws, create(ws, "Go"));
        JsonObject event = events(ws).getLast();
        assertEquals(List.of("sprint.started", "ACTIVE"),
                List.of(event.getString("type"), event.getJsonObject("sprint").getString("state")));
    }

    @Test
    void startingASecondSprintOnABoardWithAnActiveOneIsA409NamingIt() {
        Seeded ws = workspace();
        String first = create(ws, "First");
        String second = create(ws, "Second");
        start(ws, first);
        problem(given().post(sprintPath(ws.key(), second) + "/start"), 409)
                .body("detail", startsWith("sprint " + second + " cannot start: sprint " + first + " is active"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"active", "completed"})
    void startingASprintThatIsNotPlannedIsA409(String state) {
        Seeded ws = workspace();
        String sprint = create(ws, "Once");
        start(ws, sprint);
        if (state.equals("completed")) {
            complete(ws, sprint);
        }
        problem(given().post(sprintPath(ws.key(), sprint) + "/start"), 409)
                .body("detail", equalTo("sprint " + sprint + " is " + state + "; only a planned sprint starts"));
    }

    @Test
    void startingAnUnknownSprintIsA404() {
        Seeded ws = workspace();
        problem(given().post(sprintPath(ws.key(), ws.key() + "-S9") + "/start"), 404);
    }

    // --- POST .../sprints/{sprint}/complete ----------------------------------------------------

    @Test
    void completeAnswers200WithTheCompletedSprint() {
        Seeded ws = workspace();
        String sprint = create(ws, "Done");
        start(ws, sprint);
        given().post(sprintPath(ws.key(), sprint) + "/complete").then().statusCode(200)
                .body("key", equalTo(sprint))
                .body("state", equalTo("COMPLETED"))
                .body("closed", org.hamcrest.Matchers.notNullValue());
    }

    /**
     * Where an item of the sprint is at completion, and whether it stays: an item in an end state
     * is finished, delivered ({@code done}) or not ({@code no-go}), and stays; every other leaves.
     */
    static Stream<Arguments> itemStates() {
        return Stream.of(
                Arguments.of("backlog", false), Arguments.of("todo", false), Arguments.of("in-progress", false),
                Arguments.of("in-review", false), Arguments.of("done", true), Arguments.of("no-go", true));
    }

    @ParameterizedTest
    @MethodSource("itemStates")
    void completeMovesAnItemToTheBacklogUnlessItIsInAnEndState(String column, boolean stays) {
        Seeded ws = workspace();
        String sprint = create(ws, "Ending");
        String item = ws.key() + "-1";
        item(ws, item, column);
        add(ws, sprint, item, 1);
        start(ws, sprint);
        complete(ws, sprint);
        assertEquals(stays ? sprint : null, sprintOf(ws, item));
    }

    /** The guard on the matrix above: a state the template adds without a row fails here. */
    @Test
    void everyScrumStateHasARowInTheCompletionMatrix() {
        assertEquals(SCRUM_COLUMNS.stream().map(c -> (String) c.getFirst()).collect(Collectors.toSet()),
                itemStates().map(a -> (String) a.get()[0]).collect(Collectors.toSet()));
    }

    @Test
    void completeMovesTheUnfinishedToTheSprintItNames() {
        Seeded ws = workspace();
        String sprint = create(ws, "Ending");
        String next = create(ws, "Next");
        String item = ws.key() + "-1";
        item(ws, item, "todo");
        add(ws, sprint, item, 1);
        start(ws, sprint);
        json().body("{\"moveTo\": \"" + next + "\"}").post(sprintPath(ws.key(), sprint) + "/complete")
                .then().statusCode(200);
        assertEquals(next, sprintOf(ws, item));
    }

    @Test
    void completeAppendsSprintCompletedThenOneEventPerMovedItem() {
        Seeded ws = workspace();
        String sprint = create(ws, "Ending");
        item(ws, ws.key() + "-1", "todo");
        add(ws, sprint, ws.key() + "-1", 1);
        start(ws, sprint);
        int before = events(ws).size();
        complete(ws, sprint);
        assertEquals(List.of("sprint.completed", "item.updated"),
                events(ws).subList(before, events(ws).size()).stream().map(e -> e.getString("type")).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"planned", "completed"})
    void completingASprintThatIsNotActiveIsA409(String state) {
        Seeded ws = workspace();
        String sprint = create(ws, "Not active");
        if (state.equals("completed")) {
            start(ws, sprint);
            complete(ws, sprint);
        }
        problem(given().post(sprintPath(ws.key(), sprint) + "/complete"), 409)
                .body("detail", equalTo("sprint " + sprint + " is " + state + "; only the active sprint completes"));
    }

    /**
     * A {@code moveTo} that names no open sprint of the board: unknown, the sprint itself, completed,
     * or an open sprint of another board.
     */
    @ParameterizedTest
    @ValueSource(strings = {"unknown", "itself", "completed", "another board"})
    void completingIntoASprintThatCannotTakeTheItemsIsA422(String target) {
        Seeded ws = workspace();
        String closed = create(ws, "Closed");
        start(ws, closed);
        complete(ws, closed);
        String sprint = create(ws, "Ending");
        start(ws, sprint);
        board(ws.workspaceId(), "Second", SCRUM_COLUMNS);
        String elsewhere = json().body("{\"board\": \"" + ws.key() + "-2\"}").post(sprintsPath(ws.key()))
                .then().statusCode(201).extract().path("key");
        String moveTo = switch (target) {
            case "unknown" -> ws.key() + "-S99";
            case "itself" -> sprint;
            case "completed" -> closed;
            default -> elsewhere;
        };
        problem(json().body("{\"moveTo\": \"" + moveTo + "\"}").post(sprintPath(ws.key(), sprint) + "/complete"), 422)
                .body("violations.field", contains("moveTo"));
        given().get(sprintPath(ws.key(), sprint)).then().body("state", equalTo("ACTIVE"));
    }

    /** The values of a command are checked before the sprint's state, as for every sprint write. */
    @Test
    void aBrokenMoveToIsA422EvenOnASprintThatIsNotActive() {
        Seeded ws = workspace();
        String sprint = create(ws, "Planned");
        problem(json().body("{\"moveTo\": \"" + ws.key() + "-S99\"}").post(sprintPath(ws.key(), sprint) + "/complete"),
                422).body("violations.field", contains("moveTo"));
    }

    // --- PUT and DELETE .../sprints/{sprint}/items/{item} --------------------------------------

    @Test
    void addingAnItemAnswersItInTheSprintWithItsNewVersionAsTheETag() {
        Seeded ws = workspace();
        String sprint = create(ws, "Scope");
        item(ws, ws.key() + "-1", "todo");
        given().header("If-Match", "\"1\"").put(sprintPath(ws.key(), sprint) + "/items/" + ws.key() + "-1")
                .then().statusCode(200)
                .header("ETag", "\"2\"")
                .body("sprint", equalTo(sprint))
                .body("version", equalTo(2));
    }

    @Test
    void removingAnItemAnswersItInTheBacklog() {
        Seeded ws = workspace();
        String sprint = create(ws, "Scope");
        item(ws, ws.key() + "-1", "todo");
        add(ws, sprint, ws.key() + "-1", 1);
        given().header("If-Match", "\"2\"").delete(sprintPath(ws.key(), sprint) + "/items/" + ws.key() + "-1")
                .then().statusCode(200)
                .header("ETag", "\"3\"")
                .body("sprint", nullValue());
    }

    @Test
    void aScopeChangeAppendsItemUpdated() {
        Seeded ws = workspace();
        String sprint = create(ws, "Scope");
        item(ws, ws.key() + "-1", "todo");
        add(ws, sprint, ws.key() + "-1", 1);
        assertEquals(List.of("item.updated", "sprintId"), List.of(events(ws).getLast().getString("type"),
                events(ws).getLast().getJsonArray("changed").getString(0)));
    }

    @Test
    void aScopeChangeWithoutIfMatchIsA400() {
        Seeded ws = workspace();
        String sprint = create(ws, "Scope");
        item(ws, ws.key() + "-1", "todo");
        problem(given().put(sprintPath(ws.key(), sprint) + "/items/" + ws.key() + "-1"), 400);
    }

    @Test
    void aScopeChangeAtAStaleVersionIsA412() {
        Seeded ws = workspace();
        String sprint = create(ws, "Scope");
        item(ws, ws.key() + "-1", "todo");
        problem(given().header("If-Match", "\"7\"").put(sprintPath(ws.key(), sprint) + "/items/" + ws.key() + "-1"),
                412);
        assertEquals(null, sprintOf(ws, ws.key() + "-1"));
    }

    @Test
    void addingAnUnknownItemIsA404() {
        Seeded ws = workspace();
        String sprint = create(ws, "Scope");
        problem(given().header("If-Match", "\"1\"").put(sprintPath(ws.key(), sprint) + "/items/" + ws.key() + "-9"),
                404).body("detail", equalTo("workspace " + ws.key() + " has no item " + ws.key() + "-9"));
    }

    @Test
    void addingToAnUnknownSprintIsA404() {
        Seeded ws = workspace();
        item(ws, ws.key() + "-1", "todo");
        problem(given().header("If-Match", "\"1\"").put(sprintPath(ws.key(), ws.key() + "-S9") + "/items/"
                + ws.key() + "-1"), 404);
    }

    @Test
    void addingToACompletedSprintIsA409() {
        Seeded ws = workspace();
        String sprint = create(ws, "Closed");
        start(ws, sprint);
        complete(ws, sprint);
        item(ws, ws.key() + "-1", "todo");
        problem(given().header("If-Match", "\"1\"").put(sprintPath(ws.key(), sprint) + "/items/" + ws.key() + "-1"),
                409).body("detail", equalTo("sprint " + sprint + " is completed; its scope no longer changes"));
    }

    @Test
    void addingAnItemThatStaysInACompletedSprintIsA409() {
        Seeded ws = workspace();
        String closed = create(ws, "Closed");
        String item = ws.key() + "-1";
        item(ws, item, "done");
        add(ws, closed, item, 1);
        start(ws, closed);
        complete(ws, closed);
        String next = create(ws, "Next");
        problem(given().header("If-Match", "\"2\"").put(sprintPath(ws.key(), next) + "/items/" + item), 409)
                .body("detail", equalTo("item " + item + " is in sprint " + closed
                        + ", which is completed; it stays there"));
    }

    @Test
    void addingAnItemOfAnotherBoardIsA409() {
        Seeded ws = workspace();
        String sprint = create(ws, "Scope");
        UUID other = board(ws.workspaceId(), "Other", SCRUM_COLUMNS);
        String item = ws.key() + "-1";
        sql("""
                insert into item (id, workspace_id, board_id, column_id, key, title, rank)
                select ?, b.workspace_id, b.id, c.id, ?, 'Elsewhere', 'r'
                  from board b join board_column c on c.board_id = b.id
                 where b.id = ? and c.key = 'todo'
                """, TimeOrderedId.next(), item, other);
        problem(given().header("If-Match", "\"1\"").put(sprintPath(ws.key(), sprint) + "/items/" + item), 409)
                .body("detail", endsWith("scopes the items of another board"));
    }

    @Test
    void removingAnItemThatIsNotInTheSprintIsA409() {
        Seeded ws = workspace();
        String sprint = create(ws, "Scope");
        item(ws, ws.key() + "-1", "todo");
        problem(given().header("If-Match", "\"1\"").delete(sprintPath(ws.key(), sprint) + "/items/" + ws.key()
                + "-1"), 409).body("detail", equalTo("item " + ws.key() + "-1 is not in sprint " + sprint));
    }

    // --- two writes that race -------------------------------------------------------------------

    /*
     * Each request below passes the command's own checks before it reaches the workspace lock, which
     * a third connection holds until both wait on it; the first then writes, and the second finds
     * under the lock what the first changed. Its refusal reads as it would had it come second.
     */

    @Test
    void twoCompletionsOfOneSprintGetOneSuccessAndOne409AndOneEvent() throws Exception {
        Seeded ws = workspace();
        String sprint = create(ws, "Raced");
        start(ws, sprint);
        List<Response> answers = race(ws, () -> given().post(sprintPath(ws.key(), sprint) + "/complete"),
                () -> given().post(sprintPath(ws.key(), sprint) + "/complete"));
        answers.getFirst().then().statusCode(200);
        problem(answers.getLast(), 409)
                .body("detail", equalTo("sprint " + sprint + " is completed; only the active sprint completes"));
        assertEquals(1, events(ws).stream().filter(e -> e.getString("type").equals("sprint.completed")).count());
    }

    @Test
    void twoStartsOnOneBoardGetOneSuccessAndOne409NamingTheSprintThatWon() throws Exception {
        Seeded ws = workspace();
        String first = create(ws, "First");
        String second = create(ws, "Second");
        List<Response> answers = race(ws, () -> given().post(sprintPath(ws.key(), first) + "/start"),
                () -> given().post(sprintPath(ws.key(), second) + "/start"));
        answers.getFirst().then().statusCode(200);
        problem(answers.getLast(), 409).body("detail", equalTo("sprint " + second + " cannot start: sprint " + first
                + " is active on its board, and a board has one active sprint; complete " + first + " first"));
    }

    @Test
    void anItemAddedWhileTheSprintCompletesIsA409AndStaysInTheBacklog() throws Exception {
        Seeded ws = workspace();
        String sprint = create(ws, "Raced");
        start(ws, sprint);
        String item = ws.key() + "-1";
        item(ws, item, "todo");
        List<Response> answers = race(ws, () -> given().post(sprintPath(ws.key(), sprint) + "/complete"),
                () -> given().header("If-Match", "\"1\"").put(sprintPath(ws.key(), sprint) + "/items/" + item));
        answers.getFirst().then().statusCode(200);
        problem(answers.getLast(), 409)
                .body("detail", equalTo("sprint " + sprint + " is completed; its scope no longer changes"));
        assertEquals(null, sprintOf(ws, item));
    }

    @Test
    void anItemDeletedWhileItIsAddedIsA412() throws Exception {
        Seeded ws = workspace();
        String sprint = create(ws, "Raced");
        String item = ws.key() + "-1";
        item(ws, item, "todo");
        List<Response> answers = race(ws,
                () -> given().header("If-Match", "\"1\"").delete("/api/v1/workspaces/" + ws.key() + "/items/" + item),
                () -> given().header("If-Match", "\"1\"").put(sprintPath(ws.key(), sprint) + "/items/" + item));
        answers.getFirst().then().statusCode(204);
        problem(answers.getLast(), 412).body("detail", equalTo("item " + item + " was deleted after version 1"));
    }

    // --- a workspace bound to a backlog source -------------------------------------------------

    @ParameterizedTest
    @EnumSource(Write.class)
    void aWriteOnANativeWorkspaceSucceeds(Write write) {
        write.send(seeded(false)).then().statusCode(write.success);
    }

    @ParameterizedTest
    @EnumSource(Write.class)
    void aWriteOnABoundWorkspaceIsA409AndAppendsNothing(Write write) {
        Seeded ws = seeded(true);
        int before = events(ws).size();
        problem(write.send(ws), 409)
                .body("detail", equalTo("workspace " + ws.key() + " is read-only until write-back: its items come"
                        + " from the backlog source vault, which stays their system of record"));
        assertEquals(before, events(ws).size());
    }

    /** The guard on the matrix above: a new sprint write without a row fails here. */
    @Test
    void everySprintWriteHasARowInTheBoundMatrix() {
        Set<String> writes = Arrays.stream(SprintsResource.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(POST.class) || m.isAnnotationPresent(PUT.class)
                        || m.isAnnotationPresent(DELETE.class))
                .map(SprintWriteApiTest::route)
                .collect(Collectors.toSet());
        assertEquals(Set.of("POST ", "POST /{sprint}/start", "POST /{sprint}/complete", "PUT /{sprint}/items/{item}",
                "DELETE /{sprint}/items/{item}"), writes);
        assertEquals(writes.size(), Write.values().length);
    }

    private static String route(Method m) {
        String verb = m.isAnnotationPresent(POST.class) ? "POST" : m.isAnnotationPresent(PUT.class) ? "PUT" : "DELETE";
        Path path = m.getAnnotation(Path.class);
        return verb + " " + (path == null ? "" : path.value());
    }

    // --- fixtures ------------------------------------------------------------------------------

    /**
     * A workspace with, on its first board, a planned sprint, an active sprint holding the item
     * {@code scoped} at version 2, and the item {@code item} at version 1 in no sprint; and a planned
     * sprint on its second board, which has no active one.
     */
    private record Seeded(String key, UUID workspaceId, UUID boardId, String planned, String active, String item,
                          String scoped, String elsewhere) {

        Seeded(String key, UUID workspaceId, UUID boardId) {
            this(key, workspaceId, boardId, null, null, null, null, null);
        }
    }

    private static Seeded seeded(boolean bound) {
        Seeded ws = workspace();
        String planned = create(ws, "Planned");
        String active = create(ws, "Active");
        String item = ws.key() + "-1";
        String scoped = ws.key() + "-2";
        item(ws, item, "todo");
        item(ws, scoped, "todo");
        add(ws, active, scoped, 1);
        start(ws, active);
        board(ws.workspaceId(), "Second", SCRUM_COLUMNS);
        String elsewhere = json().body("{\"board\": \"" + ws.key() + "-2\"}").post(sprintsPath(ws.key()))
                .then().statusCode(201).extract().path("key");
        if (bound) {
            sql("update workspace set source = 'vault' where id = ?", ws.workspaceId());
        }
        return new Seeded(ws.key(), ws.workspaceId(), ws.boardId(), planned, active, item, scoped, elsewhere);
    }

    /**
     * Sends {@code first}, then {@code second}, while a third connection holds the workspace row, and
     * releases it once both wait on it, so they write in that order; answers both.
     */
    private static List<Response> race(Seeded ws, Supplier<Response> first, Supplier<Response> second)
            throws Exception {
        try (Connection blocker = connection()) {
            blocker.setAutoCommit(false);
            try (PreparedStatement lock = blocker.prepareStatement("select 1 from workspace where id = ? for update")) {
                lock.setObject(1, ws.workspaceId());
                lock.executeQuery().close();
            }
            CompletableFuture<Response> one = CompletableFuture.supplyAsync(first);
            awaitLockWaiters(1);
            CompletableFuture<Response> two = CompletableFuture.supplyAsync(second);
            awaitLockWaiters(2);
            blocker.commit();
            return List.of(one.get(30, TimeUnit.SECONDS), two.get(30, TimeUnit.SECONDS));
        }
    }

    /** Waits until {@code n} sessions of this database wait on a lock. */
    private static void awaitLockWaiters(int n) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        while (Instant.now().isBefore(deadline)) {
            if (Integer.parseInt(query("""
                    select count(*)::text from pg_stat_activity
                     where datname = current_database() and wait_event_type = 'Lock'
                    """).getFirst()) >= n) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError(n + " writers never waited on the workspace lock");
    }

    private static String sprintsPath(String ws) {
        return "/api/v1/workspaces/" + ws + "/sprints";
    }

    private static String sprintPath(String ws, String sprint) {
        return sprintsPath(ws) + "/" + sprint;
    }

    private static RequestSpecification json() {
        return given().contentType("application/json");
    }

    private static String create(Seeded ws, String name) {
        return json().body(new JsonObject().put("name", name).encode()).post(sprintsPath(ws.key()))
                .then().statusCode(201).extract().path("key");
    }

    private static void start(Seeded ws, String sprint) {
        given().post(sprintPath(ws.key(), sprint) + "/start").then().statusCode(200);
    }

    private static void complete(Seeded ws, String sprint) {
        given().post(sprintPath(ws.key(), sprint) + "/complete").then().statusCode(200);
    }

    private static void add(Seeded ws, String sprint, String item, long version) {
        given().header("If-Match", "\"" + version + "\"").put(sprintPath(ws.key(), sprint) + "/items/" + item)
                .then().statusCode(200);
    }

    private static ValidatableResponse problem(Response response, int status) {
        return response.then().statusCode(status)
                .contentType(startsWith(PROBLEM))
                .body("type", equalTo("about:blank"))
                .body("status", equalTo(status));
    }

    /** A workspace pinned to scrum@1 with one board holding the scrum@1 columns. */
    private static Seeded workspace() {
        String key = "SP" + SEQ.incrementAndGet();
        UUID workspaceId = TimeOrderedId.next();
        sql("""
                insert into workspace (id, key, name, template_id, template_version)
                values (?, ?, ?, (select id from workflow_template where key = 'scrum' and tenant_id is null), 1)
                """, workspaceId, key, "Workspace " + key);
        return new Seeded(key, workspaceId, board(workspaceId, "Board " + key, SCRUM_COLUMNS));
    }

    private static UUID board(UUID workspaceId, String name, List<List<Object>> columns) {
        UUID boardId = TimeOrderedId.next();
        sql("insert into board (id, workspace_id, name) values (?, ?, ?)", boardId, workspaceId, name);
        for (int ordinal = 0; ordinal < columns.size(); ordinal++) {
            List<Object> column = columns.get(ordinal);
            sql("insert into board_column (id, board_id, key, name, ordinal, on_board) values (?, ?, ?, ?, ?, ?)",
                    TimeOrderedId.next(), boardId, column.get(0), column.get(1), ordinal, column.get(2));
        }
        return boardId;
    }

    /** An item written straight into the database on the workspace's first board, at version 1, with no event. */
    private static void item(Seeded ws, String key, String column) {
        sql("""
                insert into item (id, workspace_id, board_id, column_id, key, title, rank)
                select ?, b.workspace_id, b.id, c.id, ?, ?, 'r'
                  from board b join board_column c on c.board_id = b.id
                 where b.id = ? and c.key = ?
                """, TimeOrderedId.next(), key, "Title " + key, ws.boardId(), column);
    }

    /** The key of the sprint the item is in, or null in the backlog. */
    private static String sprintOf(Seeded ws, String item) {
        List<String> found = query("""
                select s.key from item i left join sprint s on s.id = i.sprint_id
                 where i.workspace_id = ? and i.key = ?
                """, ws.workspaceId(), item);
        assertEquals(1, found.size(), "one item " + item + " in " + ws.key());
        return found.getFirst();
    }

    private static List<JsonObject> events(Seeded ws) {
        return query("select payload from workspace_event where workspace_id = ? order by seq", ws.workspaceId())
                .stream().map(JsonObject::new).toList();
    }

    private static Connection connection() throws SQLException {
        Config config = ConfigProvider.getConfig();
        return DriverManager.getConnection(
                config.getValue("quarkus.datasource.jdbc.url", String.class),
                config.getValue("quarkus.datasource.username", String.class),
                config.getValue("quarkus.datasource.password", String.class));
    }

    private static void sql(String statement, Object... params) {
        try (Connection c = connection(); PreparedStatement st = c.prepareStatement(statement)) {
            parameters(st, params);
            assertTrue(st.executeUpdate() >= 1, statement);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> query(String statement, Object... params) {
        try (Connection c = connection(); PreparedStatement st = c.prepareStatement(statement)) {
            parameters(st, params);
            List<String> out = new ArrayList<>();
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void parameters(PreparedStatement st, Object... params) throws SQLException {
        for (int i = 0; i < params.length; i++) {
            st.setObject(i + 1, params[i]);
        }
    }
}
