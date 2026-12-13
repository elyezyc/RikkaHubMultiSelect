/*
 * RikkaHubMultiSelect - 给 RikkaHub 加上对话 / 提供商 / 助手的多选批量操作
 * Copyright (C) 2026 elyezyc
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.elyezyc.rikkahubmultiselect;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 挂钩点的解析。
 *
 * <p>优先按类名直接找（快），找不到再读宿主 DEX 方法表按「方法名 + 签名」搜——
 * R8 每次发版都会重新合并文件类，3.4.0 就把 {@code ConversationItem}、{@code AssistantItem}、
 * {@code mutableStateOf}、几个图标 getter 都挪到了完全无关的类里。
 */
final class Anchors {

    interface Matcher {
        boolean matches(String descriptor);
    }

    private static DexIndex index;
    private static ClassLoader loader;
    private static final Map<String, Class<?>> CLASSES = new HashMap<>();

    private Anchors() {
    }

    static synchronized void init(String apkPath, ClassLoader classLoader) {
        loader = classLoader;
        if (index != null || apkPath == null) {
            return;
        }
        long start = System.currentTimeMillis();
        try {
            index = DexIndex.fromApk(apkPath);
            XLog.i("已索引宿主 DEX，方法名 " + index.entries().size() + " 条，用时 "
                    + (System.currentTimeMillis() - start) + "ms");
        } catch (Throwable t) {
            XLog.e("读宿主 DEX 失败，只能按类名找挂钩点", t);
        }
    }

    static boolean ready() {
        return index != null;
    }

    /** 按方法名 + 签名找方法。 */
    static Method method(String name, Matcher matcher) {
        List<Method> found = methods(java.util.Collections.singletonList(name), matcher, 1);
        return found.isEmpty() ? null : found.get(0);
    }

    /** 名字以前缀匹配（Text-、Icon-、mutableStateOf 这类带混淆后缀的）。 */
    static Method methodByPrefix(String prefix, Matcher matcher) {
        List<Method> found = methods(java.util.Collections.singletonList(prefix), matcher, 1);
        return found.isEmpty() ? null : found.get(0);
    }

    static List<Method> methods(List<String> names, Matcher matcher, int limit) {
        List<Method> result = new ArrayList<>();
        if (index == null || loader == null) {
            return result;
        }
        for (DexIndex.Entry entry : index.entries()) {
            if (entry.constructor) {
                continue;
            }
            boolean nameMatches = false;
            for (String name : names) {
                if (entry.methodName.equals(name) || entry.methodName.startsWith(name)) {
                    nameMatches = true;
                    break;
                }
            }
            if (!nameMatches || !matcher.matches(entry.descriptor)) {
                continue;
            }
            Class<?> type = load(entry.className);
            if (type == null) {
                continue;
            }
            Method method = findMethod(type, entry.methodName, entry.descriptor);
            if (method != null) {
                result.add(method);
                if (result.size() >= limit) {
                    break;
                }
            }
        }
        return result;
    }

    static Method inClass(Class<?> type, String name, Matcher matcher) {
        if (type == null) {
            return null;
        }
        for (Method method : type.getDeclaredMethods()) {
            if (method.getName().equals(name) && matcher.matches(descriptorOf(method))) {
                method.setAccessible(true);
                return method;
            }
        }
        return null;
    }

    /** 找 MenuItemColors 这类构造函数：N 个 long，或者 N 个 long 加一个 int。 */
    static Constructor<?> constructor(Class<?> type, int longs, int ints) {
        if (type == null) {
            return null;
        }
        for (Constructor<?> constructor : type.getDeclaredConstructors()) {
            Class<?>[] types = constructor.getParameterTypes();
            if (types.length != longs + ints) {
                continue;
            }
            boolean ok = true;
            for (int i = 0; i < longs; i++) {
                ok &= types[i] == long.class;
            }
            for (int i = longs; i < types.length; i++) {
                ok &= types[i] == int.class;
            }
            if (ok) {
                constructor.setAccessible(true);
                return constructor;
            }
        }
        return null;
    }

    static Class<?> load(String className) {
        if (className == null || loader == null) {
            return null;
        }
        Class<?> cached = CLASSES.get(className);
        if (cached != null) {
            return cached;
        }
        try {
            Class<?> type = Class.forName(className, false, loader);
            CLASSES.put(className, type);
            return type;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static ClassLoader loader() {
        return loader;
    }

    // ---------------------------------------------------------------- 描述符

    static String descriptorOf(Method method) {
        StringBuilder sb = new StringBuilder("(");
        for (Class<?> type : method.getParameterTypes()) {
            sb.append(descriptorOf(type));
        }
        return sb.append(')').append(descriptorOf(method.getReturnType())).toString();
    }

    static String descriptorOf(Class<?> type) {
        if (type.isArray()) {
            return type.getName().replace('.', '/');
        }
        if (type == void.class) {
            return "V";
        }
        if (type == boolean.class) {
            return "Z";
        }
        if (type == byte.class) {
            return "B";
        }
        if (type == char.class) {
            return "C";
        }
        if (type == short.class) {
            return "S";
        }
        if (type == int.class) {
            return "I";
        }
        if (type == long.class) {
            return "J";
        }
        if (type == float.class) {
            return "F";
        }
        if (type == double.class) {
            return "D";
        }
        return "L" + type.getName().replace('.', '/') + ";";
    }

    /** 描述符里的参数个数。 */
    static int paramCount(String descriptor) {
        int count = 0;
        int i = 1;
        while (i < descriptor.length() && descriptor.charAt(i) != ')') {
            char c = descriptor.charAt(i);
            if (c == '[') {
                i++;
                continue;
            }
            if (c == 'L') {
                i = descriptor.indexOf(';', i) + 1;
            } else {
                i++;
            }
            count++;
        }
        return count;
    }

    private static Method findMethod(Class<?> type, String name, String descriptor) {
        for (Method method : type.getDeclaredMethods()) {
            if (method.getName().equals(name) && descriptorOf(method).equals(descriptor)) {
                method.setAccessible(true);
                return method;
            }
        }
        return null;
    }
}
