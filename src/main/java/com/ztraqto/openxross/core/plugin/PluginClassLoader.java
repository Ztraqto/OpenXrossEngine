package com.ztraqto.openxross.core.plugin;

import java.net.URL;
import java.net.URLClassLoader;

/**
 * External Pluginごとに生成される独立したクラスローダーである。
 * これを破棄(close)することで、クラス定義をメモリから消去しホットスワップを実現する。
 */
public class PluginClassLoader extends URLClassLoader {
    private final String ownedPackage;
    private final java.util.List<String> ownedPackages;

    public PluginClassLoader(URL[] urls, ClassLoader parent) {
        this(urls, parent, null);
    }
    /** Baton plugins own their main package. Missing classes cannot leak in from an old parent JAR. */
    public PluginClassLoader(URL[] urls, ClassLoader parent, String mainClass) {
        this(urls, parent, mainClass, new String[0]);
    }
    public PluginClassLoader(URL[] urls, ClassLoader parent, String mainClass, String[] extraPackages) {
        super(urls, parent);
        ownedPackage = mainClass == null ? null : mainClass.substring(0, mainClass.lastIndexOf('.') + 1);
        var packages = new java.util.ArrayList<String>();
        if (ownedPackage != null) {
            packages.add(ownedPackage);
            for (String prefix : extraPackages) packages.add(prefix + ".");
        }
        ownedPackages = java.util.List.copyOf(packages);
    }

    @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> type = findLoadedClass(name);
            if (type == null && ownedPackage != null && !shared(name)) {
                try { type = findClass(name); }
                catch (ClassNotFoundException missing) {
                    if (ownedPackages.stream().anyMatch(name::startsWith)) throw missing;
                }
            }
            if (type == null) type = super.loadClass(name, false);
            if (resolve) resolveClass(type);
            return type;
        }
    }

    private static boolean shared(String name) {
        return name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("jdk.")
                || name.startsWith("sun.") || name.startsWith("com.ztraqto.openxross.")
                || name.startsWith("net.dv8tion.jda.") || name.startsWith("org.slf4j.")
                || name.startsWith("com.fasterxml.jackson.");
    }

    @Override public URL getResource(String name) {
        URL own = ownedPackage == null ? null : findResource(name);
        if (own == null && ownedPackages.stream().anyMatch(prefix -> name.startsWith(prefix.replace('.', '/')))) return null;
        return own == null ? super.getResource(name) : own;
    }
}
