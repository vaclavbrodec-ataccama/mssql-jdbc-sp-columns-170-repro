import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.ConsoleHandler;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * Minimal reproduction for: DatabaseMetaData.getColumns() probes sp_columns_170 unconditionally.
 *
 * Run with:  java -cp mssql-jdbc.jar Repro.java "<jdbc-url>"
 *
 * Prints, in order:
 *   1. server identification (@@VERSION, EngineEdition, product major version, compatibility level)
 *   2. the exact server error for a direct `EXEC sp_columns_170`
 *   3. every FINER log record the driver emits mentioning sp_columns, i.e. the probe and the fallback
 *   4. the column metadata getColumns() actually returned, to show the fallback produced correct data
 */
public class Repro {

    private static final String TABLE = "repro_sp_columns_170";

    /** Collects only the driver's sp_columns log records — FINER on the whole driver is far too noisy to read. */
    static final class SpColumnsCapture extends Handler {
        final List<String> records = new ArrayList<>();

        @Override
        public void publish(LogRecord r) {
            String msg = r.getMessage();
            if (msg != null && msg.contains("sp_columns")) {
                records.add(r.getLoggerName() + " [" + r.getLevel() + "] " + msg);
            }
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: java -cp mssql-jdbc.jar Repro.java \"<jdbc-url>\"");
            System.exit(2);
        }
        String url = args[0];

        SpColumnsCapture capture = new SpColumnsCapture();
        capture.setLevel(Level.ALL);
        Logger driverLog = Logger.getLogger("com.microsoft.sqlserver.jdbc");
        driverLog.setLevel(Level.FINER);
        driverLog.addHandler(capture);
        // Keep the driver's own FINER firehose off stdout; we print the captured subset ourselves.
        driverLog.setUseParentHandlers(false);
        for (Handler h : Logger.getLogger("").getHandlers()) {
            if (h instanceof ConsoleHandler) {
                h.setLevel(Level.INFO);
            }
        }

        System.out.println("driver on classpath: " + driverVersion());

        try (Connection c = connectWithRetry(url)) {
            section("1. Server identification");
            printScalar(c, "SELECT @@VERSION", "@@VERSION");
            printScalar(c, "SELECT CAST(SERVERPROPERTY('EngineEdition') AS INT)", "EngineEdition");
            printScalar(c, "SELECT CAST(SERVERPROPERTY('ProductMajorVersion') AS NVARCHAR(16))", "ProductMajorVersion");
            printScalar(c, "SELECT CAST(compatibility_level AS INT) FROM sys.databases WHERE name = DB_NAME()",
                    "compatibility_level of current DB");

            try (Statement s = c.createStatement()) {
                s.executeUpdate("IF OBJECT_ID('dbo." + TABLE + "', 'U') IS NOT NULL DROP TABLE dbo." + TABLE);
                s.executeUpdate("CREATE TABLE dbo." + TABLE + " (id INT NOT NULL, label NVARCHAR(50) NULL)");
            }

            section("2. Direct `EXEC sp_columns_170` — the exact server error");
            try (Statement s = c.createStatement()) {
                s.execute("EXEC sp_columns_170 N'" + TABLE + "', N'dbo', NULL, NULL, NULL, NULL");
                System.out.println("  UNEXPECTED: sp_columns_170 succeeded — this server has it (SQL Server 2025+?)");
            } catch (SQLException e) {
                System.out.println("  SQLState " + e.getSQLState() + " / error " + e.getErrorCode());
                System.out.println("  message: " + e.getMessage());
            }
            System.out.println("  (for contrast, sp_columns_100:)");
            try (Statement s = c.createStatement()) {
                s.execute("EXEC sp_columns_100 N'" + TABLE + "', N'dbo', NULL, NULL, NULL, NULL");
                System.out.println("  sp_columns_100 succeeded");
            } catch (SQLException e) {
                System.out.println("  sp_columns_100 ALSO failed: " + e.getMessage());
            }

            section("3. What the driver does inside a single getColumns() call");
            capture.records.clear();
            DatabaseMetaData md = c.getMetaData();
            List<String> columns = new ArrayList<>();
            try (ResultSet rs = md.getColumns(c.getCatalog(), "dbo", TABLE, "%")) {
                while (rs.next()) {
                    columns.add(rs.getString("COLUMN_NAME") + " " + rs.getString("TYPE_NAME")
                            + " (DATA_TYPE=" + rs.getInt("DATA_TYPE") + ", COLUMN_SIZE=" + rs.getInt("COLUMN_SIZE") + ")");
                }
            }
            if (capture.records.isEmpty()) {
                System.out.println("  no sp_columns log records captured — driver did not take the probe path");
            } else {
                for (String r : capture.records) {
                    System.out.println("  " + r);
                }
            }

            section("4. getColumns() result — the fallback returns correct metadata");
            System.out.println("  " + columns.size() + " column(s):");
            for (String col : columns) {
                System.out.println("    " + col);
            }

            try (Statement s = c.createStatement()) {
                s.executeUpdate("DROP TABLE dbo." + TABLE);
            }
        }
    }

    private static String driverVersion() {
        try {
            Class<?> di = Class.forName("com.microsoft.sqlserver.jdbc.SQLServerDriver");
            Object d = di.getDeclaredConstructor().newInstance();
            int major = (int) di.getMethod("getMajorVersion").invoke(d);
            int minor = (int) di.getMethod("getMinorVersion").invoke(d);
            return major + "." + minor;
        } catch (Exception e) {
            return "unknown (" + e + ")";
        }
    }

    /** The service container is usually still starting when the job begins; retry rather than add a healthcheck. */
    private static Connection connectWithRetry(String url) throws SQLException, InterruptedException {
        SQLException last = null;
        for (int attempt = 1; attempt <= 40; attempt++) {
            try {
                return DriverManager.getConnection(url);
            } catch (SQLException e) {
                last = e;
                Thread.sleep(3000);
            }
        }
        throw last;
    }

    private static void printScalar(Connection c, String sql, String label) {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            if (rs.next()) {
                System.out.println("  " + label + ": " + rs.getString(1).replace("\n", " ").replace("\t", " "));
            }
        } catch (SQLException e) {
            System.out.println("  " + label + ": <failed: " + e.getMessage() + ">");
        }
    }

    private static void section(String title) {
        System.out.println();
        System.out.println("=== " + title);
    }
}
