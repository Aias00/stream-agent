package org.streamagent.infrastructure.persistence;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.OffsetDateTime;

/** Database epoch time must not reinterpret a timezone-less DATETIME in the JVM zone. */
public final class DatabaseClock {
    private DatabaseClock() {}

    public static long now(JdbcTemplate db) {
        return db.execute(
                (ConnectionCallback<Long>)
                        connection -> {
                            boolean mysql =
                                    "MySQL"
                                            .equals(
                                                    connection
                                                            .getMetaData()
                                                            .getDatabaseProductName());
                            try (var statement = connection.createStatement();
                                    var rows =
                                            statement.executeQuery(
                                                    mysql
                                                            ? "SELECT"
                                                                  + " UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000"
                                                            : "SELECT CURRENT_TIMESTAMP(3)")) {
                                rows.next();
                                return mysql
                                        ? rows.getLong(1)
                                        : rows.getObject(1, OffsetDateTime.class)
                                                .toInstant()
                                                .toEpochMilli();
                            }
                        });
    }
}
