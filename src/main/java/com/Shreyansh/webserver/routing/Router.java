package com.Shreyansh.webserver.routing;

import com.Shreyansh.webserver.annotations.DeleteMapping;
import com.Shreyansh.webserver.annotations.GetMapping;
import com.Shreyansh.webserver.annotations.PatchMapping;
import com.Shreyansh.webserver.annotations.PostMapping;
import com.Shreyansh.webserver.annotations.PutMapping;
import com.Shreyansh.webserver.annotations.RequestMapping;
import com.Shreyansh.webserver.annotations.RestController;
import com.Shreyansh.webserver.http.HttpMethod;
import com.Shreyansh.webserver.http.HttpRequest;
import com.Shreyansh.webserver.http.HttpResponse;
import com.Shreyansh.webserver.http.HttpStatus;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

public class Router {
    private static final Logger LOGGER = Logger.getLogger(Router.class.getName());
    private final TrieNode root;

    public Router() {
        this.root = new TrieNode();
    }

    public void addRoute(HttpMethod httpMethod, String path, RouteHandler routeHandler) {
        String[] segments = path.split("/");
        TrieNode currentNode = root;

        for (String segment : segments) {
            if (segment.isEmpty()) {
                continue;
            }
            if (segment.startsWith("{") && segment.endsWith("}") && segment.length() > 2) {
                String paramName = segment.substring(1, segment.length() - 1);
                TrieNode paramChild = currentNode.getParamChild();
                if (paramChild == null) {
                    paramChild = new TrieNode();
                    paramChild.setParamName(paramName);
                    currentNode.setParamChild(paramChild);
                } else if (!paramName.equals(paramChild.getParamName())) {
                    throw new IllegalArgumentException("Conflicting path variable names at same level: {"
                            + paramChild.getParamName() + "} vs {" + paramName + "}");
                }
                currentNode = paramChild;
            } else {
                currentNode = currentNode.getChildren().computeIfAbsent(segment, k -> new TrieNode());
            }
        }
        if (currentNode.getHandlers().containsKey(httpMethod)) {
            throw new IllegalArgumentException("Duplicate route registered: " + httpMethod + " " + path);
        }
        currentNode.getHandlers().put(httpMethod, routeHandler);
    }

    public HttpResponse route(HttpRequest request) {
        String path = request.getPath();
        HttpMethod httpMethod = request.getMethod();

        // Strip query string before routing — "/api/search?q=hello" -> "/api/search"
        int queryIndex = path.indexOf('?');
        if (queryIndex != -1) {
            path = path.substring(0, queryIndex);
        }

        String[] segments = path.split("/");
        TrieNode currentNode = root;
        Map<String, String> pathParams = null;

        for (String segment : segments) {
            if (segment.isEmpty()) {
                continue;
            }
            TrieNode next = currentNode.getChildren().get(segment);
            if (next == null) {
                next = currentNode.getParamChild();
                if (next == null) {
                    HttpResponse httpResponse = new HttpResponse();
                    httpResponse.setStatus(HttpStatus.NOT_FOUND);
                    return httpResponse;
                }
                if (pathParams == null) {
                    pathParams = new HashMap<>();
                }
                pathParams.put(next.getParamName(), URLDecoder.decode(segment, StandardCharsets.UTF_8));
            }
            currentNode = next;
        }

        RouteHandler routeHandler = currentNode.getHandlers().get(httpMethod);
        if (routeHandler == null && httpMethod == HttpMethod.HEAD) {
            // RFC 9110 §9.3.2: HEAD is identical to GET without a response body
            routeHandler = currentNode.getHandlers().get(HttpMethod.GET);
        }
        if (routeHandler != null) {
            if (pathParams != null) {
                request.setPathParams(pathParams);
            }
            return routeHandler.handle(request);
        } else if (!currentNode.getHandlers().isEmpty()) {
            // Path exists but method doesn't match — 405 Method Not Allowed with Allow header (RFC 9110)
            String allowed = currentNode.getHandlers().keySet().stream()
                    .map(Enum::name)
                    .sorted()
                    .collect(Collectors.joining(", "));
            HttpResponse httpResponse = new HttpResponse();
            httpResponse.setStatus(HttpStatus.METHOD_NOT_ALLOWED);
            httpResponse.addHeaders("Allow", allowed);
            httpResponse.addHeaders("Content-Type", "application/json");
            httpResponse.setBody("{\"error\": \"Method Not Allowed\"}");
            return httpResponse;
        } else {
            HttpResponse httpResponse = new HttpResponse();
            httpResponse.setStatus(HttpStatus.NOT_FOUND);
            return httpResponse;
        }
    }

    /**
     * Scans a {@link RestController} instance for {@link GetMapping} and {@link PostMapping}
     * methods, validates their signatures, and registers them as routes.
     *
     * @param controller controller object to register
     * @throws IllegalArgumentException if a mapped method has an invalid signature or duplicates an existing route
     */
    public void registerController(Object controller) {
        Class<?> controllerClass = controller.getClass();
        if (!controllerClass.isAnnotationPresent(RestController.class)) { return; }

        String basePath = controllerClass.isAnnotationPresent(RequestMapping.class)
                ? controllerClass.getAnnotation(RequestMapping.class).value()
                : "";

        for (Method method : controllerClass.getDeclaredMethods()) {
            if (method.isAnnotationPresent(GetMapping.class)) {
                registerMethod(controller, controllerClass, method, HttpMethod.GET,
                        combinePaths(basePath, method.getAnnotation(GetMapping.class).value()));
            }
            if (method.isAnnotationPresent(PostMapping.class)) {
                registerMethod(controller, controllerClass, method, HttpMethod.POST,
                        combinePaths(basePath, method.getAnnotation(PostMapping.class).value()));
            }
            if (method.isAnnotationPresent(PutMapping.class)) {
                registerMethod(controller, controllerClass, method, HttpMethod.PUT,
                        combinePaths(basePath, method.getAnnotation(PutMapping.class).value()));
            }
            if (method.isAnnotationPresent(DeleteMapping.class)) {
                registerMethod(controller, controllerClass, method, HttpMethod.DELETE,
                        combinePaths(basePath, method.getAnnotation(DeleteMapping.class).value()));
            }
            if (method.isAnnotationPresent(PatchMapping.class)) {
                registerMethod(controller, controllerClass, method, HttpMethod.PATCH,
                        combinePaths(basePath, method.getAnnotation(PatchMapping.class).value()));
            }
        }
    }

    private static String combinePaths(String basePath, String methodPath) {
        String base = basePath == null ? "" : basePath.trim();
        String sub = methodPath == null ? "" : methodPath.trim();
        if (base.isEmpty()) {
            return sub.startsWith("/") ? sub : "/" + sub;
        }
        if (base.endsWith("/") && sub.startsWith("/")) {
            return base + sub.substring(1);
        }
        if (!base.endsWith("/") && !sub.startsWith("/") && !sub.isEmpty()) {
            return base + "/" + sub;
        }
        return base + sub;
    }

    private void registerMethod(Object controller, Class<?> controllerClass, Method method, HttpMethod httpMethod, String path) {
        if (method.getReturnType() != HttpResponse.class
                || method.getParameterCount() != 1
                || method.getParameterTypes()[0] != HttpRequest.class) {
            throw new IllegalArgumentException("Controller method " + controllerClass.getSimpleName() + "." + method.getName()
                    + " must have signature HttpResponse method(HttpRequest)");
        }
        RouteHandler handler = request -> {
            try {
                return (HttpResponse) method.invoke(controller, request);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                LOGGER.log(Level.WARNING, "Error executing " + httpMethod + " " + path, cause);
                HttpResponse errorResponse = new HttpResponse();
                errorResponse.setStatus(HttpStatus.INTERNAL_ERROR);
                errorResponse.addHeaders("Content-Type", "application/json");
                errorResponse.setBody("{\"error\": \"Internal Server Error\"}");
                return errorResponse;
            } catch (Exception e) {
                LOGGER.log(Level.WARNING, "Error invoking " + httpMethod + " " + path, e);
                HttpResponse errorResponse = new HttpResponse();
                errorResponse.setStatus(HttpStatus.INTERNAL_ERROR);
                errorResponse.addHeaders("Content-Type", "application/json");
                errorResponse.setBody("{\"error\": \"Internal Server Error\"}");
                return errorResponse;
            }
        };
        this.addRoute(httpMethod, path, handler);
        LOGGER.info("Mapped " + httpMethod + ": " + path + " onto " + controllerClass.getSimpleName() + "." + method.getName());
    }
}
