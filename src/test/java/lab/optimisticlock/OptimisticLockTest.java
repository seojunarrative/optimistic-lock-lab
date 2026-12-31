package lab.optimisticlock;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;

import static lab.optimisticlock.DbSession.SnapshotIsolation.OFF;
import static lab.optimisticlock.DbSession.SnapshotIsolation.ON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(20)
class OptimisticLockTest {
    private final StudySettingDao dao = new StudySettingDao();

    @BeforeEach
    @Timeout(20)
    void resetSetting() throws IOException, SQLException {
        String schema;
        try (var input = getClass().getResourceAsStream("/schema.sql")) {
            if (input == null) throw new IOException("Missing schema.sql");
            schema = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (var setup = DbSession.open("준비", OFF)) {
            setup.step("초기화", c -> {
                try (var statement = c.createStatement()) {
                    statement.execute(schema);
                    statement.executeUpdate("DELETE FROM study_setting WHERE id = 1");
                    statement.executeUpdate("INSERT INTO study_setting (id, name, version) VALUES (1, '기본 설정', 0)");
                }
                return null;
            });
            setup.commit();
        }
    }

    @Test
    @DisplayName("1. 버전 조건이 없으면 B가 A의 커밋된 변경을 덮어쓴다")
    void overwriteLosesTheFirstUpdate() throws SQLException {
        try (var a = DbSession.open("A", OFF); var b = DbSession.open("B", OFF)) {
            var first = readInitial(a);
            var second = readInitial(b);

            int rowsA = a.step("수정", c -> dao.overwriteName(c, first.id(), "A의 설정"));
            assertThat(rowsA).isOne();
            a.commit();
            assertCommitted("A의 설정", 0);

            int rowsB = b.step("수정", c -> dao.overwriteName(c, second.id(), "B의 설정"));
            assertThat(rowsB).isOne();
            b.commit();
        }
        assertCommitted("B의 설정", 0);
    }

    @Test
    @DisplayName("2. 버전 조건이 있으면 오래된 버전을 읽은 B의 수정은 0행이다")
    void versionCheckRejectsStaleUpdate() throws SQLException {
        try (var a = DbSession.open("A", OFF); var b = DbSession.open("B", OFF)) {
            var first = readInitial(a);
            var second = readInitial(b);

            int rowsA = a.step("수정", c -> dao.updateNameIfVersion(c, first.id(), "A의 설정", first.version()));
            assertThat(rowsA).isOne();
            a.commit();
            assertCommitted("A의 설정", 1);

            int rowsB = b.step("수정", c -> dao.updateNameIfVersion(c, second.id(), "B의 설정", second.version()));
            assertThat(rowsB).as("rows updated by B").isZero();
            b.rollback();
        }
        assertCommitted("A의 설정", 1);
    }

    @Test
    @DisplayName("3. 스냅샷 격리가 ON이면 DB가 B의 수정을 1020 오류로 거절한다")
    void snapshotIsolationRejectsStaleUpdateWithError1020() throws SQLException {
        try (var a = DbSession.open("A", ON); var b = DbSession.open("B", ON)) {
            var first = readInitial(a);
            var second = readInitial(b);

            int rowsA = a.step("수정", c -> dao.updateNameIfVersion(c, first.id(), "A의 설정", first.version()));
            assertThat(rowsA).isOne();
            a.commit();
            assertCommitted("A의 설정", 1);

            var failure = assertThrows(SQLException.class, () ->
                    b.step("수정", c -> dao.updateNameIfVersion(c, second.id(), "B의 설정", second.version())));
            assertThat(failure.getErrorCode()).isEqualTo(1020);
            b.rollback();
        }
        assertCommitted("A의 설정", 1);
    }

    @Test
    @DisplayName("최신 버전을 읽고 수정하면 버전이 1에서 2로 오른다")
    void updateWithCurrentVersionSucceeds() throws SQLException {
        try (var first = DbSession.open("첫 수정", OFF)) {
            var setting = readInitial(first);
            assertThat(first.<Integer>step("수정", c ->
                    dao.updateNameIfVersion(c, setting.id(), "첫 번째 설정", setting.version()))).isOne();
            first.commit();
        }
        try (var second = DbSession.open("둘째 수정", OFF)) {
            var setting = second.step("조회", c -> dao.find(c, 1));
            assertThat(setting.version()).isOne();
            assertThat(second.<Integer>step("수정", c ->
                    dao.updateNameIfVersion(c, setting.id(), "두 번째 설정", setting.version()))).isOne();
            second.commit();
        }
        assertCommitted("두 번째 설정", 2);
    }

    private StudySetting readInitial(DbSession session) throws SQLException {
        var setting = session.step("조회", c -> dao.find(c, 1));
        assertThat(setting).isEqualTo(new StudySetting(1, "기본 설정", 0));
        return setting;
    }

    private void assertCommitted(String name, long version) throws SQLException {
        try (var check = DbSession.open("확인", OFF)) {
            var setting = check.step("커밋된 데이터 조회", c -> dao.find(c, 1));
            assertThat(setting).isEqualTo(new StudySetting(1, name, version));
        }
    }
}
