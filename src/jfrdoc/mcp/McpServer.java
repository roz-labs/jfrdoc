package jfrdoc.mcp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jfrdoc.json.JsonException;
import jfrdoc.json.JsonObject;
import jfrdoc.json.JsonArray;
import jfrdoc.tools.JfrAllocationTool;
import jfrdoc.tools.JfrExceptionsTool;
import jfrdoc.tools.JfrGcStatsTool;
import jfrdoc.tools.JfrIoTool;
import jfrdoc.tools.JfrLockContentionTool;
import jfrdoc.tools.JfrMemoryTool;
import jfrdoc.tools.JfrNativeMethodsTool;
import jfrdoc.tools.JfrSummaryTool;
import jfrdoc.tools.JfrTopMethodsTool;
import jfrdoc.tools.Tool;

/**
 * MCP server over stdio: newline-delimited JSON-RPC 2.0 on stdin/stdout.
 * stdout carries protocol messages ONLY; all logging goes to stderr.
 *
 * Implements the subset a tools-only server needs: initialize, ping,
 * tools/list, tools/call. Requests are handled serially — acceptable for
 * typical recordings (seconds per call); see README for large-file caveats.
 */
public final class McpServer {

    static final String SERVER_VERSION = "0.1.0";
    static final String DEFAULT_PROTOCOL_VERSION = "2025-06-18";
    static final Set<String> SUPPORTED_PROTOCOL_VERSIONS =
            Set.of("2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25");

    static final int PARSE_ERROR = -32700;
    static final int METHOD_NOT_FOUND = -32601;
    static final int INVALID_PARAMS = -32602;

    final Map<String, Tool> tools = new LinkedHashMap<>();
    final PrintStream out;

    McpServer(List<Tool> toolList, PrintStream out) {
        toolList.forEach(t -> tools.put(t.toolName(), t));
        this.out = out;
    }

    public static void main(String[] args) throws IOException {
        var out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        // Guard against tool code (or the JVM) printing to stdout and corrupting
        // the protocol stream: everything via System.out goes to stderr instead.
        System.setOut(System.err);

        var server = new McpServer(List.of(
                new JfrSummaryTool(),
                new JfrTopMethodsTool(),
                new JfrGcStatsTool(),
                new JfrAllocationTool(),
                new JfrMemoryTool(),
                new JfrLockContentionTool(),
                new JfrExceptionsTool(),
                new JfrIoTool(),
                new JfrNativeMethodsTool()), out);
        server.run(new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)));
    }

    void run(BufferedReader in) throws IOException {
        System.err.println("jfrdoc-mcp " + SERVER_VERSION + " ready (" + tools.size() + " tools)");
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isBlank()) continue;
            handleLine(line);
        }
    }

    void handleLine(String line) {
        JsonObject message;
        try {
            message = JsonObject.parse(line);
        } catch (JsonException e) {
            reply(errorResponse(null, PARSE_ERROR, "parse error: " + e.getMessage()));
            return;
        }

        Object id = message.opt("id");
        String method = message.optString("method", "");

        if (id == null || method.startsWith("notifications/")) {
            return; // notifications get no response
        }

        var response = switch (method) {
            case "initialize" -> initialize(id, message.optJsonObject("params"));
            case "ping" -> result(id, new JsonObject());
            case "tools/list" -> result(id, toolsList());
            case "tools/call" -> toolsCall(id, message.optJsonObject("params"));
            default -> errorResponse(id, METHOD_NOT_FOUND, "method not found: " + method);
        };
        reply(response);
    }

    JsonObject initialize(Object id, JsonObject params) {
        String requested = params == null ? "" : params.optString("protocolVersion", "");
        String version = SUPPORTED_PROTOCOL_VERSIONS.contains(requested)
                ? requested
                : DEFAULT_PROTOCOL_VERSION;
        return result(id, new JsonObject()
                .put("protocolVersion", version)
                .put("capabilities", new JsonObject().put("tools", new JsonObject()))
                .put("serverInfo", new JsonObject()
                        .put("name", "jfrdoc")
                        .put("version", SERVER_VERSION)));
    }

    JsonObject toolsList() {
        var list = new JsonArray();
        for (var tool : tools.values()) {
            list.put(new JsonObject()
                    .put("name", tool.toolName())
                    .put("description", tool.description())
                    .put("inputSchema", JsonObject.parse(tool.inputSchema())));
        }
        return new JsonObject().put("tools", list);
    }

    JsonObject toolsCall(Object id, JsonObject params) {
        if (params == null || !params.has("name")) {
            return errorResponse(id, INVALID_PARAMS, "tools/call requires params.name");
        }
        var tool = tools.get(params.getString("name"));
        if (tool == null) {
            return errorResponse(id, INVALID_PARAMS, "unknown tool: " + params.getString("name"));
        }
        var arguments = params.optJsonObject("arguments");
        if (arguments == null) arguments = new JsonObject();

        String pathGuard = validateJfrPath(arguments);
        String output = pathGuard != null ? pathGuard : executeSafely(tool, arguments);

        return result(id, new JsonObject()
                .put("content", new JsonArray().put(new JsonObject()
                        .put("type", "text")
                        .put("text", output)))
                .put("isError", output.startsWith("Error:")));
    }

    /** Every jfrdoc tool takes a `path`; only .jfr files are legitimate input. */
    static String validateJfrPath(JsonObject arguments) {
        if (!(arguments.opt("path") instanceof String path)) return null;
        if (!path.endsWith(".jfr")) {
            return "Error: only .jfr files are accepted (got: " + path + ")";
        }
        return null;
    }

    static String executeSafely(Tool tool, JsonObject arguments) {
        long start = System.nanoTime();
        try {
            return tool.execute(arguments);
        } catch (RuntimeException e) {
            return "Error: " + tool.toolName() + " failed: " + e;
        } finally {
            long millis = (System.nanoTime() - start) / 1_000_000;
            System.err.println(tool.toolName() + " completed in " + millis + " ms");
        }
    }

    static JsonObject result(Object id, JsonObject result) {
        return new JsonObject()
                .put("jsonrpc", "2.0")
                .put("id", id)
                .put("result", result);
    }

    static JsonObject errorResponse(Object id, int code, String message) {
        return new JsonObject()
                .put("jsonrpc", "2.0")
                .put("id", id == null ? JsonObject.NULL : id)
                .put("error", new JsonObject()
                        .put("code", code)
                        .put("message", message));
    }

    void reply(JsonObject response) {
        out.println(response.toString());
    }
}
