package com.Shreyansh.webserver.routing;

import com.Shreyansh.webserver.http.HttpMethod;
import java.util.HashMap;
import java.util.Map;

public class TrieNode {
    private final Map<String, TrieNode> children = new HashMap<>();
    private final Map<HttpMethod, RouteHandler> handlers = new HashMap<>();
    private TrieNode paramChild;
    private String paramName;

    public TrieNode() {}

    public Map<String, TrieNode> getChildren() {
        return children;
    }

    public Map<HttpMethod, RouteHandler> getHandlers() {
        return handlers;
    }

    public TrieNode getParamChild() {
        return paramChild;
    }

    public void setParamChild(TrieNode paramChild) {
        this.paramChild = paramChild;
    }

    public String getParamName() {
        return paramName;
    }

    public void setParamName(String paramName) {
        this.paramName = paramName;
    }
}
