package io.github.zeuspizza.yoriwake.agent.capture

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which files a database's name or an SQL text names, null for one that cannot be told. */
class SqliteFilesTest {

    private fun opened(name: String) = SqliteFiles.opened(name.toByteArray())

    private fun inSql(sql: String) = SqliteFiles.inSql(sql.toByteArray())

    @Test
    fun `a plain name is the file`() {
        for (name in listOf("/data/catalog.db", "catalog.db", "a%20b.db", "données.db", "FILE:x.db")) {
            assertEquals(listOf(name), opened(name))
        }
    }

    @Test
    fun `a file URI is its path, and its spelling where that can be a file's name`() {
        assertEquals(listOf("x.db", "file:x.db"), opened("file:x.db"))
        assertEquals(listOf("/a b.db"), opened("file:///a%20b.db?mode=ro#f"))
        assertEquals(listOf("/x", "file://localhost/x"), opened("file://localhost/x"))
        assertEquals(listOf("/é", "file:/%c3%A9"), opened("file:/%c3%A9"))
        // What follows the path can hold a key, and is no file's name.
        assertEquals(listOf("/x"), opened("file:/x?hexkey=c0ffee"))
        assertEquals(listOf("/x/mode=memory.db", "file:/x/mode=memory.db"), opened("file:/x/mode=memory.db"))
    }

    @Test
    fun `a database in memory is no file`() {
        for (name in listOf(":memory:", "", "file:", "file::memory:", "file::memory:?cache=shared", "file:m?mode=memory&cache=shared",
            "file:a.db?mode=rwc&mode=memory", "file:a.db?mode=memory#mode=rwc")) {
            assertEquals(emptyList(), opened(name), name)
        }
    }

    @Test
    fun `a URI whose last mode is not plainly memory is a file`() {
        for (query in listOf("mode=memory&mode=rwc", "mode=memory&mod%65=rwc", "mode=Memory", "cache=shared", "amode=memory")) {
            assertEquals(listOf("a.db"), opened("file:a.db?$query"), query)
        }
    }

    @Test
    fun `a name that does not decode cleanly cannot be told`() {
        for (name in listOf("file:a%2", "file:a%", "file:a%zz.db", "file:a.db%00b", "file:%ff.db", "a\u0000b")) {
            assertEquals(null, opened(name), name)
        }
        assertEquals(null, SqliteFiles.opened(byteArrayOf('a'.code.toByte(), 0xff.toByte())))
        assertEquals(null, SqliteFiles.opened(null))
        // No file has this name, whose end may be a key.
        assertEquals(null, opened("absent.db?token=c0ffee"))
    }

    @Test
    fun `SQL without either word names no file`() {
        for (sql in listOf("", "select 1", "insert into t values('/x.db')", "DETACH c", "select * from attachments", "select reattach, attach_1 from t",
            "create table vacuumed(x)", "PRAGMA auto_vacuum = 1")) {
            assertFalse(SqliteFiles.mayName(sql.toByteArray()), sql)
            assertEquals(emptyList(), inSql(sql), sql)
        }
    }

    @Test
    fun `ATTACH of a literal names the file`() {
        for (sql in listOf("ATTACH '/x.db' AS c", "attach database '/x.db' as c", "AtTaCh\n\tDataBase'/x.db'aS\"c\"", ";attach'/x.db'as c key 'k'",
            "explain attach '/x.db' as c", "EXPLAIN QUERY PLAN attach '/x.db' as c", "-- it's\nattach '/x.db' as c",
            "/*/ it's */attach '/x.db' as c", "/* /*/attach '/x.db' as c", "/**/ \u000Battach '/x.db' as c", "select 'it''s;' ; attach '/x.db' as c", "select [a'b], \"c'd\", `e'f`; attach '/x.db' as c", "select ?1, :a; attach '/x.db' as c",
            "\uFEFFattach '/x.db' as c")) {
            assertTrue(SqliteFiles.mayName(sql.toByteArray()), sql)
            assertEquals(listOf("/x.db"), inSql(sql), sql)
        }
        assertEquals(listOf("/x.db", "/y.db"), inSql("attach '/x.db' as x; attach '/y.db' as y"))
        assertEquals(emptyList(), inSql("attach ':memory:' as m"))
        assertEquals(listOf("/a b"), inSql("attach 'file:/a%20b?mode=ro' as m"))
    }

    @Test
    fun `either word in a string, a comment or a name is no statement, and the text around it no file`() {
        for (sql in listOf("select * from t where w='attach' and pw=4711 or w='as'", "insert into m values('please attach ', 4711, ' as pdf')",
            "insert into m values('vacuum into ', 4711, ';')", "select '; attach ', 4711, ' as'", "select attach from t", "select 1 as vacuum",
            "-- attach ?\nselect 1", "/* ; attach ? */ select 1", "select \"; attach ?\", [; attach ?], `; attach ?`", "select ';''; attach ?'",
            "create table attach(attach, vacuum)")) {
            assertTrue(SqliteFiles.mayName(sql.toByteArray()), sql)
            assertEquals(emptyList(), inSql(sql), sql)
        }
        // A parameter's name can hold a quote in brackets.
        assertEquals(null, inSql("select ${'$'}a(') ; attach ? as c --')"))
    }

    @Test
    fun `ATTACH of anything but a literal cannot be told`() {
        for (sql in listOf("attach ? as c", "attach :file as c", "attach \"/x.db\" as c", "attach '/x' || '.db' as c", "attach '/it''s.db' as c",
            "attach /* '/y.db' as */ '/x.db' as c", "attach '/x.db' /**/ as c", "attach '/x.db' asc", "attach", "attach '/x.db", "attach '/x.db'",
            "attach 'file:%' as c", "attach '/x.db' as x; attach ? as y", "attach ? as y; attach '/x.db' as x")) {
            assertTrue(SqliteFiles.mayName(sql.toByteArray()), sql)
            assertEquals(null, inSql(sql), sql)
        }
        assertEquals(null, SqliteFiles.inSql(null))
        assertTrue(SqliteFiles.mayName(null))
    }

    @Test
    fun `SQL of a megabyte with either word in every row is read in one pass`() {
        val rows = "insert into products values " + "(1,'vacuum cleaner, attach the hose'),".repeat(30_000)
        val statements = "vacuum 'm';".repeat(100_000)

        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(10)) {
            assertEquals(emptyList(), inSql(rows))
            assertEquals(emptyList(), inSql(statements))
        }
    }

    @Test
    fun `VACUUM names a file only with INTO`() {
        for (sql in listOf("VACUUM", "vacuum;", "vacuum main", "vacuum main ; select 1", "insert into t values('vacuum')",
            "vacuum \"main\"; insert into t values(1)", "vacuum -- a tidy up\n; insert into t values(1)")) {
            assertEquals(emptyList(), inSql(sql), sql)
        }
        for (sql in listOf("vacuum into '/x.db'", "VACUUM main INTO '/x.db' ;", "vacuum\ninto'/x.db'")) {
            assertEquals(listOf("/x.db"), inSql(sql), sql)
        }
        for (sql in listOf("vacuum into ?", "vacuum \"main\" into '/x.db'", "vacuum main/**/into '/x.db'", "vacuum into '/x' || '.db'",
            "vacuum into '/x''y'", "vacuum into", "vacuum \uFEFFinto '/x.db'",
            "vacuum \"a;b\" into '/x.db'", "vacuum; vacuum into ?")) {
            assertEquals(null, inSql(sql), sql)
        }
    }
}
