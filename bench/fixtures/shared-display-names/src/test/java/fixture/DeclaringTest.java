package fixture;

import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class DeclaringTest {
    @Nested
    class Inner {
        @Test
        void i() {
            String running = DeclaringTest.this.getClass().getSimpleName();
            assertFalse(System.getProperty("fixture.nested", "").contains(running),
                    "planted failure in " + running);
        }
    }
}
