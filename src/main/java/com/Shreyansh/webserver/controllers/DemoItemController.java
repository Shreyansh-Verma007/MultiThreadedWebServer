package com.Shreyansh.webserver.controllers;

import com.Shreyansh.webserver.annotations.DeleteMapping;
import com.Shreyansh.webserver.annotations.GetMapping;
import com.Shreyansh.webserver.annotations.PatchMapping;
import com.Shreyansh.webserver.annotations.PostMapping;
import com.Shreyansh.webserver.annotations.PutMapping;
import com.Shreyansh.webserver.annotations.RequestMapping;
import com.Shreyansh.webserver.annotations.RestController;
import com.Shreyansh.webserver.http.HttpRequest;
import com.Shreyansh.webserver.http.HttpResponse;
import com.Shreyansh.webserver.http.HttpStatus;

import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * In-memory CRUD demo controller for exercising HTTP methods, query parameters, and path variables.
 */
@RestController
@RequestMapping("/api/items")
public class DemoItemController {
    private static final String DEFAULT_CATEGORY = "general";
    private static final int MAX_ITEMS = 1000;
    private static final int MAX_FIELD_LENGTH = 200;

    private final ConcurrentHashMap<Integer, Item> items = new ConcurrentHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger(1);

    public DemoItemController() {
        seed("HTTP/1.1 Parser", "networking");
        seed("Trie Router", "routing");
        seed("LRU Static Cache", "storage");
    }

    @GetMapping("")
    public HttpResponse listItems(HttpRequest request) {
        String query = request.getQueryParam("q");
        String category = request.getQueryParam("category");

        Integer limit = parseOptionalNonNegativeInt(request.getQueryParam("limit"));
        if (request.getQueryParam("limit") != null && limit == null) {
            return JsonUtil.error(HttpStatus.BAD_REQUEST, "Query parameter 'limit' must be a non-negative integer");
        }
        Integer offset = parseOptionalNonNegativeInt(request.getQueryParam("offset"));
        if (request.getQueryParam("offset") != null && offset == null) {
            return JsonUtil.error(HttpStatus.BAD_REQUEST, "Query parameter 'offset' must be a non-negative integer");
        }

        String lowerQuery = query == null ? null : query.toLowerCase();
        List<Item> matched = items.values().stream()
                .filter(item -> category == null || category.isEmpty() || item.category().equalsIgnoreCase(category))
                .filter(item -> lowerQuery == null || lowerQuery.isEmpty()
                        || item.name().toLowerCase().contains(lowerQuery)
                        || item.category().toLowerCase().contains(lowerQuery))
                .sorted(Comparator.comparingInt(Item::id))
                .toList();

        int start = offset == null ? 0 : Math.min(offset, matched.size());
        int end = limit == null ? matched.size() : Math.min(start + limit, matched.size());
        List<Item> page = matched.subList(start, end);

        String itemsJson = page.stream()
                .map(Item::toJson)
                .collect(Collectors.joining(", ", "[", "]"));
        String body = "{\"total\": " + matched.size()
                + ", \"count\": " + page.size()
                + ", \"items\": " + itemsJson + "}";
        return JsonUtil.json(HttpStatus.OK, body);
    }

    @GetMapping("/{id}")
    public HttpResponse getItem(HttpRequest request) {
        Integer id = parseId(request);
        if (id == null) {
            return JsonUtil.error(HttpStatus.BAD_REQUEST, "Invalid item id");
        }
        Item item = items.get(id);
        if (item == null) {
            return JsonUtil.error(HttpStatus.NOT_FOUND, "Item not found");
        }
        return JsonUtil.json(HttpStatus.OK, item.toJson());
    }

    @PostMapping("")
    public HttpResponse createItem(HttpRequest request) {
        if (items.size() >= MAX_ITEMS) {
            return JsonUtil.error(HttpStatus.SERVICE_UNAVAILABLE, "Demo item store is full");
        }
        String body = JsonUtil.readUtf8Body(request);
        String name = JsonUtil.extractStringField(body, "name");
        if (name == null || name.isBlank()) {
            return JsonUtil.error(HttpStatus.BAD_REQUEST, "Field 'name' is required");
        }
        String category = JsonUtil.extractStringField(body, "category");
        String resolvedName = name.trim();
        String resolvedCategory = (category == null || category.isBlank()) ? DEFAULT_CATEGORY : category.trim();
        if (resolvedName.length() > MAX_FIELD_LENGTH || resolvedCategory.length() > MAX_FIELD_LENGTH) {
            return JsonUtil.error(HttpStatus.BAD_REQUEST, "Fields must not exceed " + MAX_FIELD_LENGTH + " characters");
        }
        Item created = seed(resolvedName, resolvedCategory);

        HttpResponse response = JsonUtil.json(HttpStatus.CREATED, created.toJson());
        response.addHeaders("Location", "/api/items/" + created.id());
        return response;
    }

    @PutMapping("/{id}")
    public HttpResponse replaceItem(HttpRequest request) {
        Integer id = parseId(request);
        if (id == null) {
            return JsonUtil.error(HttpStatus.BAD_REQUEST, "Invalid item id");
        }
        String body = JsonUtil.readUtf8Body(request);
        String name = JsonUtil.extractStringField(body, "name");
        if (name == null || name.isBlank()) {
            return JsonUtil.error(HttpStatus.BAD_REQUEST, "Field 'name' is required");
        }
        String category = JsonUtil.extractStringField(body, "category");
        String resolvedName = name.trim();
        String resolvedCategory = (category == null || category.isBlank()) ? DEFAULT_CATEGORY : category.trim();
        if (resolvedName.length() > MAX_FIELD_LENGTH || resolvedCategory.length() > MAX_FIELD_LENGTH) {
            return JsonUtil.error(HttpStatus.BAD_REQUEST, "Fields must not exceed " + MAX_FIELD_LENGTH + " characters");
        }

        Item updated = items.computeIfPresent(id, (key, existing) -> new Item(key, resolvedName, resolvedCategory));
        if (updated == null) {
            return JsonUtil.error(HttpStatus.NOT_FOUND, "Item not found");
        }
        return JsonUtil.json(HttpStatus.OK, updated.toJson());
    }

    @PatchMapping("/{id}")
    public HttpResponse patchItem(HttpRequest request) {
        Integer id = parseId(request);
        if (id == null) {
            return JsonUtil.error(HttpStatus.BAD_REQUEST, "Invalid item id");
        }
        String body = JsonUtil.readUtf8Body(request);
        String name = JsonUtil.extractStringField(body, "name");
        String category = JsonUtil.extractStringField(body, "category");
        if (name == null && category == null) {
            return JsonUtil.error(HttpStatus.BAD_REQUEST, "Provide at least one of 'name' or 'category'");
        }
        if ((name != null && name.isBlank()) || (category != null && category.isBlank())) {
            return JsonUtil.error(HttpStatus.BAD_REQUEST, "Updated fields must not be blank");
        }
        if ((name != null && name.trim().length() > MAX_FIELD_LENGTH)
                || (category != null && category.trim().length() > MAX_FIELD_LENGTH)) {
            return JsonUtil.error(HttpStatus.BAD_REQUEST, "Fields must not exceed " + MAX_FIELD_LENGTH + " characters");
        }

        Item updated = items.computeIfPresent(id, (key, existing) -> new Item(
                key,
                name != null ? name.trim() : existing.name(),
                category != null ? category.trim() : existing.category()
        ));
        if (updated == null) {
            return JsonUtil.error(HttpStatus.NOT_FOUND, "Item not found");
        }
        return JsonUtil.json(HttpStatus.OK, updated.toJson());
    }

    @DeleteMapping("/{id}")
    public HttpResponse deleteItem(HttpRequest request) {
        Integer id = parseId(request);
        if (id == null) {
            return JsonUtil.error(HttpStatus.BAD_REQUEST, "Invalid item id");
        }
        Item removed = items.remove(id);
        if (removed == null) {
            return JsonUtil.error(HttpStatus.NOT_FOUND, "Item not found");
        }
        return JsonUtil.json(HttpStatus.OK, "{\"deleted\": true, \"id\": " + id + "}");
    }

    private Item seed(String name, String category) {
        int id = nextId.getAndIncrement();
        Item item = new Item(id, name, category);
        items.put(id, item);
        return item;
    }

    private static Integer parseId(HttpRequest request) {
        return parseOptionalNonNegativeInt(request.getPathParam("id"));
    }

    private static Integer parseOptionalNonNegativeInt(String value) {
        if (value == null) {
            return null;
        }
        try {
            int parsed = Integer.parseInt(value);
            return parsed >= 0 ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private record Item(int id, String name, String category) {
        String toJson() {
            return "{\"id\": " + id
                    + ", \"name\": \"" + JsonUtil.escape(name)
                    + "\", \"category\": \"" + JsonUtil.escape(category) + "\"}";
        }
    }
}
