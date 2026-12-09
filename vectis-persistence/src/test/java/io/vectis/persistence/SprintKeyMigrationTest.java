// SPDX-License-Identifier: Apache-2.0
package io.vectis.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * V9 applied to a database that already holds sprints: a sprint made before it, which has no key,
 * takes the next numbers of its workspace in id order after the highest number its workspace's keys
 * hold, and each workspace's sprint counter starts there. Like {@link ItemWritePathMigrationTest}, it
 * runs in a schema of its own, seeded the way earlier versions allowed and migrated to the latest.
 */
@QuarkusTest
class SprintKeyMigrationTest {

    private static final String SCHEMA = "sprint_key_migration_probe";

    private static final String OLD = "00000000-0000-7000-8000-000000000001";
    private static final String OTHER = "00000000-0000-7000-8000-000000000002";
    private static final String QUIET = "00000000-0000-7000-8000-000000000003";
    private static final String OLD_BOARD = "00000000-0000-7000-8000-000000000011";
    private static final String OTHER_BOARD = "00000000-0000-7000-8000-000000000012";

    @Inject DataSource dataSource;

    private Flyway flyway(MigrationVersion target) {
        return Flyway.configure()
                .dataSource(dataSource)
                .schemas(SCHEMA)
                .createSchemas(true)
                .locations("classpath:db/migration")
                .target(target)
                .cleanDisabled(false)
                .load();
    }

    private Connection inProbeSchema() throws SQLException {
        Connection c = dataSource.getConnection();
        c.setAutoCommit(false);
        try (Statement st = c.createStatement()) {
            st.execute("set local search_path to " + SCHEMA);
        }
        return c;
    }

    private void run(String sql) throws SQLException {
        try (Connection c = inProbeSchema(); Statement st = c.createStatement()) {
            st.execute(sql);
            c.commit();
        }
    }

    /**
     * Three workspaces: OLD with two keyless sprints made at V3 and, from V6 on, an imported
     * {@code OLD-S4} and a key of another form; OTHER with one keyless sprint; QUIET with none.
     */
    @BeforeEach
    void seedAndMigrate() throws SQLException {
        Flyway v3 = flyway(MigrationVersion.fromVersion("3"));
        v3.clean();
        v3.migrate();
        run("""
                insert into workspace (id, key, name) values
                    ('%1$s', 'OLD', 'Old'), ('%2$s', 'OTHER', 'Other'), ('%3$s', 'QUIET', 'Quiet');
                insert into board (id, workspace_id, name) values ('%4$s', '%1$s', 'B'), ('%5$s', '%2$s', 'B');
                insert into sprint (id, board_id, name) values
                    ('00000000-0000-7000-8000-000000000041', '%4$s', 'First made here'),
                    ('00000000-0000-7000-8000-000000000042', '%4$s', 'Second made here'),
                    ('00000000-0000-7000-8000-000000000043', '%5$s', 'Other made here');
                """.formatted(OLD, OTHER, QUIET, OLD_BOARD, OTHER_BOARD));
        flyway(MigrationVersion.fromVersion("8")).migrate();
        run("""
                insert into sprint (id, board_id, key, name) values
                    ('00000000-0000-7000-8000-000000000040', '%1$s', 'OLD-S4', 'OLD-S4'),
                    ('00000000-0000-7000-8000-000000000044', '%1$s', 'OLDER-S9', 'OLDER-S9');
                """.formatted(OLD_BOARD));
        flyway(MigrationVersion.LATEST).migrate();
    }

    @AfterEach
    void dropProbe() {
        flyway(MigrationVersion.LATEST).clean();
    }

    private List<String> column(String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = inProbeSchema(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
            c.rollback();
        }
        return out;
    }

    @Test
    void aKeylessSprintTakesTheNextNumbersOfItsWorkspaceInIdOrder() throws SQLException {
        assertEquals(List.of("OLD-S4", "OLD-S5", "OLD-S6", "OTHER-S1", "OLDER-S9"),
                column("select key from sprint order by id"));
    }

    @Test
    void aKeylessSprintKeepsItsName() throws SQLException {
        assertEquals(List.of("First made here"),
                column("select name from sprint where id = '00000000-0000-7000-8000-000000000041'"));
    }

    @Test
    void theCounterStartsAfterTheHighestNumberOfTheWorkspacesOwnKeysAndAtZeroWithout() throws SQLException {
        assertEquals(List.of("6", "1", "0"), column("select sprint_seq::text from workspace order by id"));
    }

    @Test
    void everySprintHasAKeyFromNowOn() throws SQLException {
        assertEquals(List.of("NO"), column("""
                select is_nullable from information_schema.columns
                 where table_schema = '%s' and table_name = 'sprint' and column_name = 'key'
                """.formatted(SCHEMA)));
    }
}
