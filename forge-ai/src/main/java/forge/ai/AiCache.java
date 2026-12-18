package forge.ai;

import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.Lists;
import com.google.common.collect.Multimap;
import com.google.common.collect.Multimaps;

import java.util.Arrays;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Supplier;

public class AiCache {

    // stores result + args as vector
    private final static Multimap<String, List<Object>> dataMap = Multimaps.synchronizedMultimap(ArrayListMultimap.create());

    public static boolean identity(Object a, Object b) {
        return a == b;
    }

    // the cache is global for calculations that can be shared between games
    // but that also means unwanted collisions need to be considered:
    // for that you can pass Functions that compare the args
    public static <T> T getCached(String key, Supplier<T> func, List<BiFunction<Object, Object, Boolean>> argsCheck, Object... args) {
        // TODO would like a good strategy to derive default key, but there's no clean way to obtain the method name
        for (List<Object> cached : Lists.newArrayList(dataMap.get(key))) {
            boolean hit = true;
            for (int i = 0; i < args.length; i++) {
                BiFunction<Object, Object, Boolean> checker = argsCheck == null ? Object::equals : argsCheck.get(i);
                if (!checker.apply(args[i], cached.get(i + 1))) {
                    hit = false;
                    break;
                }
            }
            if (hit) {
                return (T) cached.get(0);
            }
        }
        T result = func.get();
        List<Object> cached = Lists.newArrayList(result);
        cached.addAll(Arrays.asList(args));
        dataMap.put(key, cached);
        return result;
    }

    // TODO add different scopes + staleness indicator
    public static void clear() {
        dataMap.clear();
    }

    /** Anvil: the cache's entries, for an undo that puts them back ({@code AnvilUndo}). An entry is never written
     *  after it is put, so a copy of the map is enough. The cache is one for the process, so this is exact only
     *  where one game plays at a time. */
    public static Object snapshot() {
        synchronized (dataMap) {
            return ArrayListMultimap.create(dataMap);
        }
    }

    @SuppressWarnings("unchecked")
    public static void restore(final Object snapshot) {
        synchronized (dataMap) {
            dataMap.clear();
            dataMap.putAll((Multimap<String, List<Object>>) snapshot);
        }
    }

    /** Anvil: the live map, for a proof that walks it. Not for play. */
    public static Object contents() {
        return dataMap;
    }

}
