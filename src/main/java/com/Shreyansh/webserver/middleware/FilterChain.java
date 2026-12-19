package com.Shreyansh.webserver.middleware;

import com.Shreyansh.webserver.http.HttpRequest;
import com.Shreyansh.webserver.http.HttpResponse;

import java.util.ArrayList;
import java.util.List;

public class FilterChain { //Runs registered filters
    private final List<Filter> filters = new ArrayList<>();

    public FilterChain() {}

    public void addFilter(Filter filter) {
        filters.add(filter);
    }

    public boolean execute(HttpRequest request, HttpResponse response) {
        for (Filter filter : filters) {
            if (!filter.filter(request, response)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns the first registered filter matching the given type, or {@code null} if none is present.
     *
     * @param type filter class to look up
     * @param <T>  filter type
     * @return matching filter instance, or {@code null}
     */
    public <T extends Filter> T findFilter(Class<T> type) {
        for (Filter filter : filters) {
            if (type.isInstance(filter)) {
                return type.cast(filter);
            }
        }
        return null;
    }
}
