/*
 * CFR 0.152, copyright (c) 2011-2019 Lee Benfield.
 * SPDX-License-Identifier: MIT
 */
package org.benf.cfr.reader.util.output;

import org.benf.cfr.reader.bytecode.analysis.variables.Keywords;
import org.benf.cfr.reader.util.MiscConstants;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipFile;

public class IllegalIdentifierReplacement implements IllegalIdentifierDump, AutoCloseable {
    private static final ThreadLocal<IllegalIdentifierReplacement> activeJob = new ThreadLocal<>();
    private static final String CLASS_PREFIX = "CfrRenamed";
    private static final String CLASS_SUFFIX = ".class";

    private final Map<String, String> identifiers = new HashMap<>();
    private final Map<String, String> classes = new HashMap<>();
    private final Set<String> reservedClassNames = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    private int nextIdentifier;
    private int nextClass;

    private IllegalIdentifierReplacement() {
    }

    // CFR's factory is static, but the aliases must only live for the active driver invocation.
    public static IllegalIdentifierReplacement openJob(File input) throws IOException {
        if (activeJob.get() != null) throw new IllegalStateException("CFR renaming is already active");
        IllegalIdentifierReplacement renaming = new IllegalIdentifierReplacement();
        try (ZipFile jar = new ZipFile(input)) {
            var entries = jar.entries();
            while (entries.hasMoreElements()) {
                renaming.reserveClassNames(entries.nextElement().getName());
            }
        }
        activeJob.set(renaming);
        return renaming;
    }

    public static IllegalIdentifierReplacement getInstance() {
        IllegalIdentifierReplacement renaming = activeJob.get();
        if (renaming == null) throw new IllegalStateException("CFR renaming requires an active job");
        return renaming;
    }

    @Override
    public void close() {
        activeJob.remove();
    }

    public static boolean isIllegal(String identifier) {
        if (identifier.endsWith(MiscConstants.DOT_THIS) || identifier == MiscConstants.THIS || identifier == MiscConstants.NEW) {
            return false;
        }
        return isIllegalIdentifier(identifier);
    }

    public static boolean isIllegalMethodName(String name) {
        return !name.equals(MiscConstants.INIT_METHOD) && !name.equals(MiscConstants.STATIC_INIT_METHOD) && isIllegal(name);
    }

    @Override
    public String getLegalIdentifierFor(String identifier) {
        if (!isIllegal(identifier)) return identifier;
        return identifiers.computeIfAbsent(identifier, name -> "cfr_renamed_" + nextIdentifier++);
    }

    @Override
    public String getLegalShortName(String shortName) {
        if (!isIllegalIdentifier(shortName)) return shortName;
        return classes.computeIfAbsent(shortName, name -> nextClassAlias());
    }

    private String nextClassAlias() {
        String alias;
        do {
            alias = CLASS_PREFIX + nextClass++;
        } while (reservedClassNames.contains(alias));
        return alias;
    }

    private void reserveClassNames(String path) {
        int end = path.length() - CLASS_SUFFIX.length();
        if (end < 1 || !path.regionMatches(true, end, CLASS_SUFFIX, 0, CLASS_SUFFIX.length())) return;
        int start = path.lastIndexOf('/') + 1;
        if (path.regionMatches(true, start, CLASS_PREFIX, 0, CLASS_PREFIX.length())) {
            reservedClassNames.add(path.substring(start, end));
        }
        for (int index = path.indexOf('$', start); index >= 0; index = path.indexOf('$', index + 1)) {
            int componentEnd = path.indexOf('$', index + 1);
            if (path.regionMatches(true, index + 1, CLASS_PREFIX, 0, CLASS_PREFIX.length())) {
                reservedClassNames.add(path.substring(index + 1, componentEnd < 0 ? end : componentEnd));
            }
        }
    }

    private static boolean isIllegalIdentifier(String identifier) {
        if (Keywords.isAKeyword(identifier)) return true;
        if (identifier.isEmpty()) return false;
        if (!Character.isJavaIdentifierStart(identifier.charAt(0))) return true;
        for (int index = 1; index < identifier.length(); index++) {
            char character = identifier.charAt(index);
            if (!Character.isJavaIdentifierPart(character) || Character.isIdentifierIgnorable(character)) return true;
        }
        return false;
    }
}
