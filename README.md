# mssql-jdbc `getColumns()` probes `sp_columns_170` unconditionally

Minimal, self-contained reproduction for a [mssql-jdbc](https://github.com/microsoft/mssql-jdbc) issue.

`SQLServerDatabaseMetaData.getColumns()` in driver 13.4.0 calls `sp_columns_170` with no server-version,
compatibility-level or feature check, catches the resulting `SQLException`, logs it at `FINER`, and retries
with `sp_columns_100`. Since `sp_columns_170` requires database compatibility level 170 (SQL Server 2025),
**every `getColumns()` call against any older engine produces one failed request on the server** — silently,
because the exception never reaches the application.

For an application that walks a catalog, that is one server-side error per table, on every metadata import.

## What this repro shows

[`Repro.java`](Repro.java) is a single file with no build system. It prints:

1. **Server identification** — `@@VERSION`, `EngineEdition`, `ProductMajorVersion`, and the database's
   compatibility level, so there is no ambiguity about what it ran against.
2. **The exact server error** for a direct `EXEC sp_columns_170`, with `sp_columns_100` run immediately
   afterwards for contrast. This is the error the driver swallows.
3. **Every `FINER` record the driver emits mentioning `sp_columns` during one `getColumns()` call** — i.e.
   the probe and the fallback, captured by a log handler rather than quoted from memory. (Turning `FINER`
   on for the whole driver produces far too much output to read, so the handler filters to `sp_columns`.)
4. **The metadata `getColumns()` returned**, to show the fallback produces correct results — which is
   exactly why this goes unnoticed.

## Why the matrix

The [workflow](.github/workflows/repro.yml) runs **two driver versions against two server versions**:

| | 13.2.1.jre11 | 13.4.0.jre11 |
| --- | --- | --- |
| SQL Server 2019 | | |
| SQL Server 2022 | | |

The driver axis is the substantive one: **13.2.1 predates the `sp_columns_170` probe and 13.4.0 has it**, so
the two logs bracket the change exactly and show it is a behaviour change rather than a property of the
server. The server axis shows it is not specific to one version.

## Running it yourself

In CI: push, or trigger the workflow manually — it needs no secrets.

Locally, against any SQL Server below 2025:

```bash
docker run -d --name mssql -p 1433:1433 \
  -e ACCEPT_EULA=Y -e MSSQL_SA_PASSWORD='Repro_Pass123!' \
  mcr.microsoft.com/mssql/server:2022-latest

curl -sSfLO https://repo1.maven.org/maven2/com/microsoft/sqlserver/mssql-jdbc/13.4.0.jre11/mssql-jdbc-13.4.0.jre11.jar

java -cp mssql-jdbc-13.4.0.jre11.jar Repro.java \
  "jdbc:sqlserver://127.0.0.1:1433;databaseName=master;user=sa;password=Repro_Pass123!;encrypt=true;trustServerCertificate=true"
```

Requires JDK 11 or newer for single-file source execution; the driver jar is `jre11`.

The SA password here is a throwaway for a disposable container. Do not reuse it for anything.

## Notes

- The program creates and drops one two-column table, `dbo.repro_sp_columns_170`. It makes no other changes.
- Nothing here is specific to any particular deployment; there is no customer or vendor data in this repo.
- Take any of this code freely — it exists only to make the issue easy to verify.
