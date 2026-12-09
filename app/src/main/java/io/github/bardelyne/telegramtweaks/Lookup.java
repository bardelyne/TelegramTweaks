package io.github.bardelyne.telegramtweaks;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindClass;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.ClassData;
import org.luckypray.dexkit.result.MethodData;
import org.luckypray.dexkit.wrap.DexClass;
import org.luckypray.dexkit.wrap.DexMethod;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Properties;
import java.util.function.Supplier;

/**
 * Finds obfuscated Telegram classes and methods by what they look like rather than by name, using
 * DexKit. Results are cached per installed APK, so DexKit only scans once after each Telegram update.
 * Call {@link #close()} when all features are installed.
 */
final class Lookup implements AutoCloseable {

    private static boolean nativeLoaded;

    private final Env env;
    private final File cacheFile;
    private final Properties cache = new Properties();
    private DexKitBridge bridge;
    private boolean dirty;

    Lookup(Env env) {
        this.env = env;
        this.cacheFile = new File(env.dir, "lookup.properties");
        // Android installs each Telegram version into a new directory, so this changes on every update.
        File apk = new File(env.app.sourceDir);
        String apkKey = apk.getAbsolutePath() + "|" + apk.length() + "|" + apk.lastModified();
        if (cacheFile.isFile()) {
            try (FileInputStream in = new FileInputStream(cacheFile)) {
                cache.load(in);
            } catch (Exception ignored) {
            }
        }
        if (!apkKey.equals(cache.getProperty("apk"))) {
            cache.clear();
            cache.setProperty("apk", apkKey);
            dirty = true;
        }
    }

    /** The single method matching {@code matcher}, or null if there is none or more than one. */
    Method method(String name, Supplier<MethodMatcher> matcher) {
        return method(name, matcher, m -> true);
    }

    /**
     * Like {@link #method(String, Supplier)}, for when DexKit's matcher can't express everything:
     * candidates are narrowed further by {@code filter} on the loaded {@link Method}.
     */
    Method method(String name, Supplier<MethodMatcher> matcher, java.util.function.Predicate<Method> filter) {
        String cached = cache.getProperty("method." + name);
        if (cached != null) {
            try {
                return new DexMethod(cached).getMethodInstance(env.classLoader, null);
            } catch (Throwable t) {
                env.w("cached " + name + " no longer resolves, rescanning: " + t);
            }
        }
        DexKitBridge b = bridge();
        if (b == null) return null;
        try {
            long start = System.nanoTime();
            List<MethodData> found = new java.util.ArrayList<>();
            for (MethodData d : b.findMethod(FindMethod.create().matcher(matcher.get()))) {
                try {
                    if (filter.test(d.getMethodInstance(env.classLoader))) found.add(d);
                } catch (Throwable ignored) {
                    // constructors and unloadable candidates can't be what we want
                }
            }
            if (!single(name, found, start)) return null;
            MethodData data = found.get(0);
            remember("method." + name, data.getDescriptor());
            return data.getMethodInstance(env.classLoader);
        } catch (Throwable t) {
            env.e(name + ": DexKit search failed", t);
            return null;
        }
    }

    /** The single class matching {@code matcher}, or null if there is none or more than one. */
    Class<?> type(String name, Supplier<ClassMatcher> matcher) {
        String cached = cache.getProperty("class." + name);
        if (cached != null) {
            try {
                return new DexClass(cached).getInstance(env.classLoader);
            } catch (Throwable t) {
                env.w("cached " + name + " no longer resolves, rescanning: " + t);
            }
        }
        DexKitBridge b = bridge();
        if (b == null) return null;
        try {
            long start = System.nanoTime();
            List<ClassData> found = b.findClass(FindClass.create().matcher(matcher.get()));
            if (!single(name, found, start)) return null;
            ClassData data = found.get(0);
            remember("class." + name, data.getDescriptor());
            return data.getInstance(env.classLoader);
        } catch (Throwable t) {
            env.e(name + ": DexKit search failed", t);
            return null;
        }
    }

    @Override
    public void close() {
        if (bridge != null) {
            bridge.close();
            bridge = null;
        }
        if (dirty) {
            try (FileOutputStream out = new FileOutputStream(cacheFile)) {
                cache.store(out, "Telegram Tweaks lookup cache; delete to force a rescan");
            } catch (Exception e) {
                env.w("could not save lookup cache: " + e);
            }
            dirty = false;
        }
    }

    private boolean single(String name, List<?> found, long start) {
        long ms = (System.nanoTime() - start) / 1_000_000;
        if (found.size() != 1) {
            env.w(name + ": expected 1 match, found " + found.size() + " " + found + " (" + ms + " ms)");
            return false;
        }
        env.i(name + " -> " + found.get(0) + " (" + ms + " ms)");
        return true;
    }

    private void remember(String key, String descriptor) {
        cache.setProperty(key, descriptor);
        dirty = true;
    }

    private DexKitBridge bridge() {
        if (bridge != null) return bridge;
        if (!loadNative()) return null;
        try {
            bridge = DexKitBridge.create(env.app.sourceDir);
        } catch (Throwable t) {
            env.e("could not open " + env.app.sourceDir + " with DexKit", t);
        }
        return bridge;
    }

    private boolean loadNative() {
        if (nativeLoaded) return true;
        try {
            System.loadLibrary("dexkit");
            nativeLoaded = true;
        } catch (Throwable first) {
            // The module's class loader may not know the module's native library directory.
            try {
                String dir = env.module.getModuleApplicationInfo().nativeLibraryDir;
                System.load(new File(dir, "libdexkit.so").getAbsolutePath());
                nativeLoaded = true;
            } catch (Throwable second) {
                env.e("could not load libdexkit.so", second);
            }
        }
        return nativeLoaded;
    }
}
