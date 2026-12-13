/*
 * RikkaHubMultiSelect - 给 RikkaHub 加上对话 / 提供商 / 助手的多选批量操作
 * Copyright (C) 2026 elyezyc
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.elyezyc.rikkahubmultiselect;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 读宿主 APK 里的 DEX 方法表，按「方法名 + 签名」找类。
 *
 * <p>RikkaHub 用 R8 处理过，每次发版都会把 Kotlin 文件类重新合并一次（3.4.0 里
 * {@code ConversationItem} 跑到了 {@code kotlin.io.TextStreamsKt}、{@code mutableStateOf}
 * 跑到了 {@code androidx.compose.runtime.Stack}）。按类名写死的话每次升级都要重新找一遍，
 * 所以这里直接读 DEX：方法表里存了它自己的 class_idx，找得到声明它的类。
 *
 * <p>只解析 header / string / type / proto / method 这几张表，不碰 class_data，
 * 几万条方法量级，启动时跑一次可以接受。
 */
final class DexIndex {

    static final class Entry {
        final String className;
        final String methodName;
        final String descriptor;
        final boolean constructor;

        Entry(String className, String methodName, String descriptor, boolean constructor) {
            this.className = className;
            this.methodName = methodName;
            this.descriptor = descriptor;
            this.constructor = constructor;
        }
    }

    private final Map<String, List<Entry>> byName = new HashMap<>();

    private DexIndex() {
    }

    static DexIndex fromApk(String path) throws IOException {
        DexIndex index = new DexIndex();
        try (ZipFile zip = new ZipFile(new File(path))) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!name.startsWith("classes") || !name.endsWith(".dex")) {
                    continue;
                }
                byte[] data;
                try (java.io.InputStream in = zip.getInputStream(entry)) {
                    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(
                            (int) Math.max(16, entry.getSize()));
                    byte[] buffer = new byte[1 << 16];
                    int read;
                    while ((read = in.read(buffer)) > 0) {
                        out.write(buffer, 0, read);
                    }
                    data = out.toByteArray();
                }
                index.parse(data);
            }
        }
        return index;
    }

    java.util.Collection<Entry> entries() {
        List<Entry> all = new ArrayList<>();
        for (List<Entry> list : byName.values()) {
            all.addAll(list);
        }
        return all;
    }

    List<Entry> find(String methodName) {
        List<Entry> list = byName.get(methodName);
        return list == null ? new ArrayList<>() : list;
    }

    // ---------------------------------------------------------------- 解析

    private void parse(byte[] data) {
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        if (data.length < 0x70) {
            return;
        }
        int stringIdsSize = buffer.getInt(0x38);
        int stringIdsOff = buffer.getInt(0x3C);
        int typeIdsSize = buffer.getInt(0x40);
        int typeIdsOff = buffer.getInt(0x44);
        int protoIdsSize = buffer.getInt(0x48);
        int protoIdsOff = buffer.getInt(0x4C);
        int methodIdsSize = buffer.getInt(0x58);
        int methodIdsOff = buffer.getInt(0x5C);
        if (stringIdsOff <= 0 || typeIdsOff <= 0 || protoIdsOff <= 0 || methodIdsOff <= 0) {
            return;
        }

        String[] strings = new String[stringIdsSize];
        for (int i = 0; i < stringIdsSize; i++) {
            int offset = buffer.getInt(stringIdsOff + i * 4);
            strings[i] = readString(data, offset);
        }

        int[] types = new int[typeIdsSize];
        for (int i = 0; i < typeIdsSize; i++) {
            types[i] = buffer.getInt(typeIdsOff + i * 4);
        }

        String[] protoDescriptors = new String[protoIdsSize];
        for (int i = 0; i < protoIdsSize; i++) {
            int base = protoIdsOff + i * 12;
            int returnTypeIdx = buffer.getInt(base + 4);
            int parametersOff = buffer.getInt(base + 8);
            StringBuilder sb = new StringBuilder("(");
            if (parametersOff > 0) {
                int size = buffer.getInt(parametersOff);
                for (int p = 0; p < size; p++) {
                    int typeIdx = buffer.getShort(parametersOff + 4 + p * 2) & 0xFFFF;
                    sb.append(strings[types[typeIdx]]);
                }
            }
            sb.append(')');
            sb.append(strings[types[returnTypeIdx]]);
            protoDescriptors[i] = sb.toString();
        }

        for (int i = 0; i < methodIdsSize; i++) {
            int base = methodIdsOff + i * 8;
            int classIdx = buffer.getShort(base) & 0xFFFF;
            int protoIdx = buffer.getShort(base + 2) & 0xFFFF;
            int nameIdx = buffer.getInt(base + 4);
            String className = strings[types[classIdx]];
            String methodName = strings[nameIdx];
            String descriptor = protoDescriptors[protoIdx];
            if (className.startsWith("L") && className.endsWith(";")) {
                className = className.substring(1, className.length() - 1).replace('/', '.');
            }
            boolean constructor = "<init>".equals(methodName);
            byName.computeIfAbsent(methodName, k -> new ArrayList<>())
                    .add(new Entry(className, methodName, descriptor, constructor));
        }
    }

    /** DEX 里的字符串是 MUTF-8（长度前缀是 uleb128，这里直接跳过）。 */
    private static String readString(byte[] data, int offset) {
        while ((data[offset] & 0x80) != 0) {
            offset++;
        }
        offset++;
        StringBuilder sb = new StringBuilder(32);
        while (offset < data.length) {
            int a = data[offset++] & 0xFF;
            if (a == 0) {
                break;
            }
            if (a < 0x80) {
                sb.append((char) a);
            } else if ((a & 0xE0) == 0xC0) {
                int b = data[offset++] & 0x3F;
                sb.append((char) (((a & 0x1F) << 6) | b));
            } else if ((a & 0xF0) == 0xE0) {
                int b = data[offset++] & 0x3F;
                int c = data[offset++] & 0x3F;
                sb.append((char) (((a & 0x0F) << 12) | (b << 6) | c));
            } else {
                // 代理对（4 字节）在 MUTF-8 里不会出现，跳过
                offset += 2;
            }
        }
        return sb.toString();
    }
}
