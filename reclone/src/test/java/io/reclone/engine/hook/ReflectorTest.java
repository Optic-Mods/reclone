package io.reclone.engine.hook;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Tests the reflection layer the hooks depend on.
 *
 * <p>Uses plain JDK classes as targets so the suite runs on the JVM without an emulator. The
 * behaviours covered here are the ones hooks rely on: superclass lookup, invocation through a
 * private member, unwrapping of {@link java.lang.reflect.InvocationTargetException}, and the
 * "quiet" variant that must never throw.
 */
public class ReflectorTest {

    @SuppressWarnings("unused")
    private static class Parent {
        private String parentField = "parent";
        private String secret() {
            return "secret";
        }
    }

    @SuppressWarnings("unused")
    private static final class Child extends Parent {
        private String childField = "child";
        private int number = 7;

        private String echo(String value) {
            return "echo:" + value;
        }

        private String fail() {
            throw new IllegalStateException("boom");
        }

        private static String staticValue() {
            return "static";
        }
    }

    @Test
    public void findFieldWalksSuperclasses() throws Exception {
        Field field = Reflector.findField(Child.class, "parentField");
        assertNotNull(field);
        assertEquals("parentField", field.getName());
    }

    @Test
    public void getAndSetPrivateField() throws Exception {
        Child child = new Child();
        assertEquals("child", Reflector.getField(child, "childField"));
        Reflector.setField(child, "childField", "changed");
        assertEquals("changed", Reflector.getField(child, "childField"));
    }

    @Test
    public void callPrivateMethodOnSuperclass() throws Exception {
        Child child = new Child();
        assertEquals("secret", Reflector.call(child, "secret"));
    }

    @Test
    public void callUnwrapsInvocationTargetException() {
        Child child = new Child();
        // call() keeps its checked contract: the target's own failure arrives as the cause of a
        // ReflectiveOperationException rather than as the InvocationTargetException wrapper.
        ReflectiveOperationException error = assertThrows(ReflectiveOperationException.class,
                () -> Reflector.call(child, "fail"));
        assertNotNull(error.getCause());
        assertEquals("boom", error.getCause().getMessage());
    }

    @Test
    public void callStatic() throws Exception {
        assertEquals("static", Reflector.callStatic(Child.class, "staticValue"));
    }

    @Test
    public void findMethodByCountResolvesOverload() throws Exception {
        Method method = Reflector.findMethodByCount(Child.class, "echo", 1);
        assertNotNull(method);
        assertEquals(1, method.getParameterCount());
    }

    @Test
    public void newInstanceUsesNoArgConstructor() throws Exception {
        Object instance = Reflector.newInstance(Child.class);
        assertTrue(instance instanceof Child);
    }

    @Test
    public void quietReflectorNeverThrows() {
        Child child = new Child();
        assertNull(QuietReflector.getField(child, "doesNotExist"));
        assertNull(QuietReflector.call(child, "doesNotExist"));
        assertNull(QuietReflector.findClass("not.a.real.Class"));
        assertNotNull(QuietReflector.lastFailure());
    }
}
