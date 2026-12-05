package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** The base a selecting run reads when none is named, the merge base with `main`, is read once per invocation. */
class DefaultBaseFunctionalTest : SelectionFunctionalFixture() {

    @Test
    fun `a later execution keeps the default base after main moved`(@TempDir dir: File) {
        // `app`, before it compiles, moves `main` to HEAD: read again there, the base would be HEAD,
        // and the Greeter edit `app`'s test reaches would no longer be a change.
        val project = committed(dir).also { project ->
            intoPom(
                project, "app",
                "<build><plugins><plugin>\n" +
                    "    <groupId>org.codehaus.mojo</groupId><artifactId>exec-maven-plugin</artifactId><version>3.5.0</version>\n" +
                    "    <executions><execution><id>move-main</id><phase>initialize</phase><goals><goal>exec</goal></goals>\n" +
                    "      <configuration><executable>git</executable><workingDirectory>\${project.basedir}</workingDirectory>\n" +
                    "        <arguments><argument>update-ref</argument><argument>refs/heads/main</argument><argument>HEAD</argument></arguments>\n" +
                    "      </configuration></execution></executions>\n" +
                    "  </plugin></plugins></build>",
            )
            git(project, "commit", "-q", "-am", "app moves main")
            git(project, "branch", "-M", "main")
        }
        val base = git(project, "rev-parse", "HEAD")
        git(project, "checkout", "-q", "-b", "feature")
        editGreeter(project)
        val feature = git(project, "rev-parse", "HEAD")
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib,app").succeeded()
        git(project, "branch", "-f", "main", base)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib,app", "-Dyoriwake.select").succeeded().output

        assertEquals(feature, git(project, "rev-parse", "main"), output)
        val lib = selectingLine(output, "lib")
        val app = selectingLine(output, "app")
        assertContains(lib, "(merge base with main): 1 changed classes")
        assertEquals(lib.substringBefore(": "), app.substringBefore(": "), output)
        assertContains(app, "(merge base with main): 1 changed classes")
        assertContains(output, "Running dev.demo.app.AppTest")
    }
}
