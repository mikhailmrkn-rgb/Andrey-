package app.andrey.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;

/**
 * Rebuilds a Claude Messages API response from its server-sent events
 * (message_start, content_block_start/delta/stop, message_delta, message_stop).
 * Blocks are kept exactly as sent so the conversation can be replayed unchanged.
 */
public final class ClaudeStream {
    public interface Listener {
        void onText(String delta);

        void onThinking();

        void onToolInput(String toolName);
    }

    private final TreeMap<Integer, JSONObject> blocks = new TreeMap<>();
    private final TreeMap<Integer, StringBuilder> json = new TreeMap<>();
    private final Set<Integer> badJson = new HashSet<>();
    private final Listener listener;
    public String stopReason, model, messageId;
    public JSONObject stopDetails, usage;
    public String error;

    public ClaudeStream(Listener l) {
        listener = l;
    }

    /** Feed one SSE event (the "data:" payload). */
    public void onEvent(String data) throws JSONException {
        JSONObject e = new JSONObject(data);
        String type = e.optString("type");
        switch (type) {
            case "message_start": {
                JSONObject m = e.getJSONObject("message");
                model = m.optString("model", model);
                messageId = m.optString("id", messageId);
                usage = m.optJSONObject("usage");
                break;
            }
            case "content_block_start": {
                int i = e.getInt("index");
                JSONObject b = new JSONObject(e.getJSONObject("content_block").toString());
                blocks.put(i, b);
                String bt = b.optString("type");
                if (bt.equals("tool_use") || bt.equals("server_tool_use")) {
                    json.put(i, new StringBuilder());
                    if (listener != null) listener.onToolInput(b.optString("name"));
                }
                if ((bt.equals("thinking") || bt.equals("redacted_thinking")) && listener != null) listener.onThinking();
                break;
            }
            case "content_block_delta": {
                int i = e.getInt("index");
                JSONObject b = blocks.get(i);
                if (b == null) break;
                JSONObject d = e.getJSONObject("delta");
                switch (d.optString("type")) {
                    case "text_delta": {
                        String t = d.optString("text");
                        b.put("text", b.optString("text") + t);
                        if (listener != null) listener.onText(t);
                        break;
                    }
                    case "input_json_delta":
                        StringBuilder sb = json.get(i);
                        if (sb == null) json.put(i, sb = new StringBuilder());
                        sb.append(d.optString("partial_json"));
                        break;
                    case "thinking_delta":
                        b.put("thinking", b.optString("thinking") + d.optString("thinking"));
                        break;
                    case "signature_delta":
                        b.put("signature", d.optString("signature"));
                        break;
                    case "citations_delta": {
                        JSONArray c = b.optJSONArray("citations");
                        if (c == null) b.put("citations", c = new JSONArray());
                        c.put(d.get("citation"));
                        break;
                    }
                    default:
                        // unknown delta kinds: keep the raw delta so nothing is lost
                        break;
                }
                break;
            }
            case "content_block_stop": {
                int i = e.getInt("index");
                JSONObject b = blocks.get(i);
                StringBuilder sb = json.get(i);
                if (b != null && sb != null) {
                    String raw = sb.toString().trim();
                    try {
                        b.put("input", raw.isEmpty() ? new JSONObject() : new JSONObject(raw));
                    } catch (JSONException ex) {
                        badJson.add(i);
                        b.put("input", new JSONObject());
                        b.put("_raw_input", raw);
                    }
                }
                break;
            }
            case "message_delta": {
                JSONObject d = e.optJSONObject("delta");
                if (d != null) {
                    if (d.has("stop_reason") && !d.isNull("stop_reason")) stopReason = d.getString("stop_reason");
                    if (d.has("stop_details") && !d.isNull("stop_details")) stopDetails = d.optJSONObject("stop_details");
                }
                if (e.has("usage")) usage = e.optJSONObject("usage");
                break;
            }
            case "error": {
                JSONObject err = e.optJSONObject("error");
                error = err == null ? data : err.optString("type") + ": " + err.optString("message");
                break;
            }
            default:
                break; // ping, message_stop
        }
    }

    /** Index in the block list of the last "fallback" boundary, or -1. */
    private int lastFallback(List<JSONObject> list) {
        int at = -1;
        for (int k = 0; k < list.size(); k++) if ("fallback".equals(list.get(k).optString("type"))) at = k;
        return at;
    }

    /** All blocks, in order. */
    public List<JSONObject> blocks() {
        return new ArrayList<>(blocks.values());
    }

    /**
     * The assistant content to send back next turn. After a mid-output fallback, blocks before the
     * last boundary that the next model must not see (thinking, unexecuted tool calls, unpaired
     * server tool calls, unknown internal blocks) are left out; the boundary block itself stays.
     */
    public JSONArray echoContent() {
        List<JSONObject> list = blocks();
        int fb = lastFallback(list);
        Set<String> resultIds = new HashSet<>();
        for (JSONObject b : list) {
            if (b.optString("type").endsWith("_tool_result") && b.has("tool_use_id")) resultIds.add(b.optString("tool_use_id"));
        }
        JSONArray out = new JSONArray();
        for (int k = 0; k < list.size(); k++) {
            JSONObject b = copyWithout(list.get(k), "_raw_input");
            String t = b.optString("type");
            if (k < fb) {
                boolean keep = t.equals("text") || t.endsWith("_tool_result")
                        || (t.equals("server_tool_use") && resultIds.contains(b.optString("id")));
                if (!keep) continue;
            }
            if (t.equals("text") && b.optString("text").isEmpty() && !b.has("citations")) continue;
            out.put(b);
        }
        return out;
    }

    private static JSONObject copyWithout(JSONObject b, String key) {
        try {
            JSONObject c = new JSONObject(b.toString());
            c.remove(key);
            return c;
        } catch (JSONException e) {
            return b;
        }
    }

    /** Client tool calls to run: only those after the last fallback boundary. */
    public List<JSONObject> toolCalls() {
        List<JSONObject> list = blocks();
        int fb = lastFallback(list);
        List<JSONObject> out = new ArrayList<>();
        for (int k = fb + 1; k < list.size(); k++) if ("tool_use".equals(list.get(k).optString("type"))) out.add(list.get(k));
        return out;
    }

    /** True if a tool call's input was not valid JSON (eager input streaming does not validate). */
    public boolean badInput(JSONObject toolUse) {
        return toolUse.has("_raw_input");
    }

    public String rawInput(JSONObject toolUse) {
        return toolUse.optString("_raw_input");
    }

    /** Visible text of the reply (after the last fallback boundary, if any). */
    public String text() {
        List<JSONObject> list = blocks();
        int fb = lastFallback(list);
        StringBuilder b = new StringBuilder();
        for (int k = fb + 1; k < list.size(); k++) if ("text".equals(list.get(k).optString("type"))) b.append(list.get(k).optString("text"));
        return b.toString();
    }

    public boolean fellBack() {
        return lastFallback(blocks()) >= 0;
    }
}
