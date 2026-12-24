package io.github.zeuspizza.yoriwake.capturescript;

import java.lang.reflect.Proxy;
import org.testng.IClass;
import org.testng.ITestNGMethod;
import org.testng.ITestResult;

/** The slice of a TestNG result the TestNG listener reads, without running TestNG. */
final class TestNgResults {

    private TestNgResults() {}

    /** As a TestNG too old to say whether it runs a failed attempt again. */
    static ITestResult of(String className, String method) {
        return of(className, method, null, null);
    }

    static ITestResult of(String className, String method, Boolean retried, Throwable thrown) {
        ClassLoader loader = TestNgResults.class.getClassLoader();
        Object testClass = Proxy.newProxyInstance(loader, new Class<?>[] {IClass.class},
                (proxy, m, args) -> "getName".equals(m.getName()) ? className : null);
        Object testMethod = Proxy.newProxyInstance(loader, new Class<?>[] {ITestNGMethod.class},
                (proxy, m, args) -> "getMethodName".equals(m.getName()) ? method : null);
        return (ITestResult) Proxy.newProxyInstance(loader, new Class<?>[] {ITestResult.class},
                (proxy, m, args) -> {
                    switch (m.getName()) {
                        case "getTestClass":
                            return testClass;
                        case "getMethod":
                            return testMethod;
                        case "wasRetried":
                            return retried;
                        case "getThrowable":
                            return thrown;
                        default:
                            return null;
                    }
                });
    }
}
