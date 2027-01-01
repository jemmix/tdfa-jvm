import org.junit.jupiter.api.Test;

/**
 * Runs the vendored OpenJDK regex tests that are {@code @run main} programs
 * (no framework of their own) under the JUnit Platform. Lives in the default
 * package with them: a named package cannot reference a default-package
 * class. Each one is a single {@code main} that stops at its first failure,
 * so the test is as granular as the program.
 */
class JdkMainSuiteTest {

    @Test
    void namedGroupsTests() {
        NamedGroupsTests.main(new String[0]);
    }
}
