package lab.optimisticlock;

import java.sql.Connection;
import java.sql.SQLException;

public final class StudySettingDao {
    public StudySetting find(Connection c, long id) throws SQLException {
        String sql = "SELECT id, name, version FROM study_setting WHERE id = ?";
        try (var statement = c.prepareStatement(sql)) {
            statement.setLong(1, id);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException("No study_setting with id " + id);
                }
                return new StudySetting(rows.getLong("id"), rows.getString("name"), rows.getLong("version"));
            }
        }
    }

    public int overwriteName(Connection c, long id, String name) throws SQLException {
        try (var statement = c.prepareStatement("UPDATE study_setting SET name = ? WHERE id = ?")) {
            statement.setString(1, name);
            statement.setLong(2, id);
            return statement.executeUpdate();
        }
    }

    public int updateNameIfVersion(Connection c, long id, String name, long expectedVersion) throws SQLException {
        String sql = """
                UPDATE study_setting
                SET name = ?, version = version + 1
                WHERE id = ? AND version = ?
                """;
        try (var statement = c.prepareStatement(sql)) {
            statement.setString(1, name);
            statement.setLong(2, id);
            statement.setLong(3, expectedVersion);
            return statement.executeUpdate();
        }
    }
}
