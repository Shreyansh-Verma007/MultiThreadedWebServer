package com.Shreyansh.webserver.core;

import com.Shreyansh.webserver.annotations.RestController;
import com.Shreyansh.webserver.routing.Router;

import java.io.File;
import java.net.JarURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.logging.Level;
import java.util.logging.Logger;

public class RouteScanner {
    private static final Logger LOGGER = Logger.getLogger(RouteScanner.class.getName());
    private final Router router;

    public RouteScanner(Router router) {
        this.router = router;
    }

    public void scan(String basePackage) {
        try {
            String path = basePackage.replace('.', '/');
            ClassLoader loader = Thread.currentThread().getContextClassLoader();
            URL url = loader.getResource(path);
            if (url == null) {
                LOGGER.warning("Can't find resource " + path);
                return;
            }

            if ("jar".equals(url.getProtocol())) {
                String prefix = path.endsWith("/") ? path : path + "/";
                JarURLConnection connection = (JarURLConnection) url.openConnection();
                connection.setUseCaches(false);
                try (JarFile jarFile = connection.getJarFile()) {
                    Enumeration<JarEntry> entries = jarFile.entries();
                    while (entries.hasMoreElements()) {
                        JarEntry entry = entries.nextElement();
                        String entryName = entry.getName();
                        if (entryName.startsWith(prefix) && entryName.endsWith(".class")) {
                            String className = entryName.substring(0, entryName.length() - 6).replace('/', '.');
                            processClass(className, loader);
                        }
                    }
                }
            } else {
                String directoryPath = URLDecoder.decode(url.getFile(), StandardCharsets.UTF_8);
                File directory = new File(directoryPath);

                if (directory.exists()) {
                    scanDirectory(directory, basePackage, loader);
                }
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Scan failed", e);
        }
    }

    private void scanDirectory(File directory, String basePackage, ClassLoader loader) {
        File[] files = directory.listFiles();
        if (files == null) { return; }
        for (File file : files) {
            if (file.isDirectory()) {
                scanDirectory(file, basePackage + "." + file.getName(), loader);
            } else if (file.getName().endsWith(".class")) {
                String className = basePackage + "." + file.getName().substring(0, file.getName().length() - 6);
                processClass(className, loader);
            }
        }
    }

    private void processClass(String className, ClassLoader loader) {
        try {
            // Avoid running static initializers for unrelated classes during scanning
            Class<?> clas = Class.forName(className, false, loader);
            if (clas.isAnnotationPresent(RestController.class)) {
                Object controller = clas.getDeclaredConstructor().newInstance();
                router.registerController(controller);
            }
        } catch (IllegalArgumentException e) {
            // Fail fast on duplicate routes, conflicting path variables, or invalid controller signatures
            throw e;
        } catch (ReflectiveOperationException | LinkageError e) {
            LOGGER.log(Level.WARNING, "Skipping class " + className, e);
        }
    }
}
