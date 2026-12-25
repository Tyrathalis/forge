package forge.game.undo;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;

/**
 * Reads and writes the fields of game objects by their offset, for {@link GameMemento}, which touches every field of
 * every object of a game at each capture. A {@link Field} costs an access check and a call that is not compiled
 * into its caller; a load by offset is one instruction.
 *
 * It uses the JDK's own accessor, which needs java.base/jdk.internal.misc exported to this code (Forge's jar manifest
 * exports it). Where it is not, {@link #ON} is false and the memento uses reflection. The offset is always one the
 * JDK gave for the very field, on an object of the class that declares it.
 */
final class FieldAccess {
    private FieldAccess() { }

    private static final MethodHandle OFFSET, GET, PUT, GET_INT, PUT_INT, GET_LONG, PUT_LONG, GET_BYTE, PUT_BYTE,
            GET_SHORT, PUT_SHORT;
    static final boolean ON;

    static {
        final MethodHandle[] h = new MethodHandle[11];
        boolean on = false;
        try {
            final Class<?> c = Class.forName("jdk.internal.misc.Unsafe");
            final Object u = c.getMethod("getUnsafe").invoke(null);
            final MethodHandles.Lookup l = MethodHandles.lookup();
            h[0] = l.findVirtual(c, "objectFieldOffset", MethodType.methodType(long.class, Field.class)).bindTo(u);
            h[1] = getter(l, c, u, "getReference", Object.class);
            h[2] = setter(l, c, u, "putReference", Object.class);
            h[3] = getter(l, c, u, "getInt", int.class);
            h[4] = setter(l, c, u, "putInt", int.class);
            h[5] = getter(l, c, u, "getLong", long.class);
            h[6] = setter(l, c, u, "putLong", long.class);
            h[7] = getter(l, c, u, "getByte", byte.class);
            h[8] = setter(l, c, u, "putByte", byte.class);
            h[9] = getter(l, c, u, "getShort", short.class);
            h[10] = setter(l, c, u, "putShort", short.class);
            on = !Boolean.getBoolean("forge.undo.reflect");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            // not exported to this code, or another class library: reflection is used
        }
        OFFSET = h[0]; GET = h[1]; PUT = h[2]; GET_INT = h[3]; PUT_INT = h[4]; GET_LONG = h[5]; PUT_LONG = h[6];
        GET_BYTE = h[7]; PUT_BYTE = h[8]; GET_SHORT = h[9]; PUT_SHORT = h[10];
        ON = on;
    }

    private static MethodHandle getter(MethodHandles.Lookup l, Class<?> c, Object u, String name, Class<?> t)
            throws ReflectiveOperationException {
        return l.findVirtual(c, name, MethodType.methodType(t, Object.class, long.class)).bindTo(u);
    }

    private static MethodHandle setter(MethodHandles.Lookup l, Class<?> c, Object u, String name, Class<?> t)
            throws ReflectiveOperationException {
        return l.findVirtual(c, name, MethodType.methodType(void.class, Object.class, long.class, t)).bindTo(u);
    }

    private static IllegalStateException failed(Throwable e) {
        return new IllegalStateException("a field could not be reached by its offset", e);
    }

    static long offset(Field f) {
        try { return (long) OFFSET.invokeExact(f); } catch (Throwable e) { throw failed(e); }
    }

    static Object get(Object o, long at) {
        try { return (Object) GET.invokeExact(o, at); } catch (Throwable e) { throw failed(e); }
    }

    static void put(Object o, long at, Object v) {
        try { PUT.invokeExact(o, at, v); } catch (Throwable e) { throw failed(e); }
    }

    /** The bits of a primitive field of `width` bytes, sign extended. They go back whole by {@link #putBits}. */
    static long getBits(Object o, long at, int width) {
        try {
            switch (width) {
                case 1: return (byte) GET_BYTE.invokeExact(o, at);
                case 2: return (short) GET_SHORT.invokeExact(o, at);
                case 4: return (int) GET_INT.invokeExact(o, at);
                default: return (long) GET_LONG.invokeExact(o, at);
            }
        } catch (Throwable e) { throw failed(e); }
    }

    static void putBits(Object o, long at, int width, long v) {
        try {
            switch (width) {
                case 1: PUT_BYTE.invokeExact(o, at, (byte) v); break;
                case 2: PUT_SHORT.invokeExact(o, at, (short) v); break;
                case 4: PUT_INT.invokeExact(o, at, (int) v); break;
                default: PUT_LONG.invokeExact(o, at, v); break;
            }
        } catch (Throwable e) { throw failed(e); }
    }
}
