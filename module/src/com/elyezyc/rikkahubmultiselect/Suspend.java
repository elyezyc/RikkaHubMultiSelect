/*
 * RikkaHubMultiSelect - 给 RikkaHub 加上对话 / 提供商 / 助手的多选批量操作
 * Copyright (C) 2026 elyezyc
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.elyezyc.rikkahubmultiselect;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 把 Kotlin 的 {@code suspend} 函数当同步函数调用。
 *
 * <p>做法是给挂起函数传一个自己的续体：函数要么直接返回结果，要么返回
 * {@code COROUTINE_SUSPENDED} 并在之后的某个线程上恢复续体。调用方线程一直等到续体被恢复为止。
 *
 * <p>注意这里**不能**用编译期的 {@code kotlin.coroutines.jvm.internal.ContinuationImpl} 去继承：
 * 模块的类由 Vector 自己的类加载器加载，它自带一份 kotlin-stdlib，继承出来的类对宿主来说
 * 是另一个类型，反射会直接拒绝（{@code IllegalArgumentException: argument has type ...}）。
 * 所以这里只用宿主的类加载器加载 {@code kotlin.coroutines.Continuation} 接口，用动态代理实现它。
 *
 * <p>宿主的挂起函数如果被 R8 把续体形参收窄成 {@code ContinuationImpl} 这类具体类，代理接不住，
 * 会抛 {@link UnsupportedOperationException}，调用方需要换非挂起的路径。
 */
final class Suspend {

    /** {@code kotlin.coroutines.intrinsics.CoroutineSingletons.COROUTINE_SUSPENDED}。 */
    private static Object coroutineSuspended;

    /** {@code kotlin.Result.Failure}：续体以失败恢复时传的就是它的实例。 */
    private static Class<?> failureType;
    private static Method failureGetter;
    private static Field failureField;

    private static ClassLoader loader;
    private static Object emptyContext;

    /** 单次宿主操作最多等这么久，避免界面卡死在某个永远不恢复的续体上。 */
    private static final long TIMEOUT_MS = 60_000L;

    private Suspend() {
    }

    static void init(ClassLoader classLoader) {
        loader = classLoader;
        Class<?> singletons = Reflect.load(classLoader, "kotlin.coroutines.intrinsics.CoroutineSingletons");
        if (singletons != null) {
            coroutineSuspended = Reflect.get(Reflect.field(singletons, "COROUTINE_SUSPENDED"), null);
        }
        if (coroutineSuspended == null) {
            XLog.i("找不到 COROUTINE_SUSPENDED，将按类名判断挂起");
        }

        Class<?> failure = Reflect.load(classLoader, "kotlin.Result$Failure");
        if (failure != null) {
            failureType = failure;
            failureGetter = Reflect.method(failure, "getException", 0);
            failureField = Reflect.field(failure, "exception");
        }

        Class<?> empty = Reflect.load(classLoader, "kotlin.coroutines.EmptyCoroutineContext");
        if (empty != null) {
            emptyContext = Reflect.get(Reflect.field(empty, "INSTANCE"), null);
        }
    }

    /**
     * 阻塞调用一个挂起函数。
     *
     * @param target 调用目标
     * @param method 挂起函数（最后一个形参是续体）
     * @param args   业务形参，续体会被自动追加
     * @return 挂起函数的结果（{@code Unit} 类型时是 kotlin.Unit 实例）
     */
    static Object call(Object target, Method method, Object... args) throws Throwable {
        if (method == null) {
            throw new IllegalStateException("宿主方法不存在");
        }
        Class<?>[] parameters = method.getParameterTypes();
        Class<?> continuationType = parameters[parameters.length - 1];
        if (!continuationType.isInterface()) {
            throw new UnsupportedOperationException(
                    "宿主的续体形参收窄成了 " + continuationType.getName() + "，无法用代理传入");
        }

        final CountDownLatch latch = new CountDownLatch(1);
        final Object[] box = new Object[2];
        Object continuation = Proxy.newProxyInstance(loader, new Class<?>[]{continuationType},
                new java.lang.reflect.InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method invoked, Object[] values) {
                        String name = invoked.getName();
                        if ("resumeWith".equals(name)) {
                            Object result = values == null ? null : values[0];
                            if (result != null && failureType != null
                                    && failureType.isInstance(result)) {
                                box[1] = failureOf(result);
                            } else {
                                box[0] = result;
                            }
                            latch.countDown();
                            return null;
                        }
                        if ("getContext".equals(name)) {
                            return emptyContext;
                        }
                        if ("hashCode".equals(name)) {
                            return System.identityHashCode(proxy);
                        }
                        if ("equals".equals(name)) {
                            return proxy == (values == null ? null : values[0]);
                        }
                        if ("toString".equals(name)) {
                            return "RikkaHubMultiSelect$Continuation";
                        }
                        return null;
                    }
                });

        Object[] full = new Object[args.length + 1];
        System.arraycopy(args, 0, full, 0, args.length);
        full[args.length] = continuation;

        Object result;
        try {
            result = method.invoke(target, full);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            throw cause == null ? e : cause;
        }

        if (isSuspended(result)) {
            if (!latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("宿主操作超过 " + (TIMEOUT_MS / 1000) + " 秒没有返回");
            }
            if (box[1] != null) {
                throw (Throwable) box[1];
            }
            return box[0];
        }
        return result;
    }

    private static boolean isSuspended(Object result) {
        if (result == null) {
            return false;
        }
        if (coroutineSuspended != null) {
            return result == coroutineSuspended;
        }
        return result.getClass().getName().startsWith("kotlin.coroutines.intrinsics.CoroutineSingletons");
    }

    private static Throwable failureOf(Object result) {
        try {
            if (failureGetter != null) {
                Object value = failureGetter.invoke(result);
                if (value instanceof Throwable) {
                    return (Throwable) value;
                }
            }
            if (failureField != null) {
                Object value = failureField.get(result);
                if (value instanceof Throwable) {
                    return (Throwable) value;
                }
            }
        } catch (Throwable ignored) {
            // 下面给个通用错误
        }
        return new IllegalStateException("宿主协程以失败结束（无法读取异常）");
    }
}
