package com.ztraqto.openxross.core.plugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

/** Rejects link/reparse components before accessing Baton state or executable artifacts. */
public final class BatonPaths {
    private BatonPaths() { }

    public static void requireNoLinks(Path path) throws IOException {
        Path absolute = path.toAbsolutePath();
        Path current = absolute.getRoot();
        check(current, absolute.equals(current));
        for (Path component : absolute) {
            current = current.resolve(component);
            check(current, current.equals(absolute));
        }
    }

    private static void check(Path path, boolean leaf) throws IOException {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
            return;
        }
        if (attributes.isSymbolicLink() || attributes.isOther()) {
            throw new IOException("Baton paths must not contain symbolic links or reparse points: " + path);
        }
        if (!leaf && !attributes.isDirectory()) {
            throw new IOException("Baton path parent must be a directory: " + path);
        }
    }
}
