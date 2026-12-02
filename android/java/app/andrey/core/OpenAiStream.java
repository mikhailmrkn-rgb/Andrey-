package app.andrey.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/** Rebuilds a streamed /v1/chat/completions reply (llama-server and other OpenAI-style servers). */
public final class OpenAiStream {
    public interface Listener {
        void onText(String delta);

        void onThinking();

        /** The server is still reading the prompt: {@code done} of {@code total} new tokens (llama-server's return_progress). */
        void onProgress(long done, long total);
    }

    private final StringBuilder text = new StringBuilder();
    private final TreeMap<Integer, JSONObject> calls = new TreeMap<>();
    private final TreeMap<Integer, StringBuilder> args = new TreeMap<>();
    private final Listener listener;
    public String finishReason;
    public String error;

    public OpenAiStream(Listener l) {
        listener = l;
    }

    public void onEvent(String data) throws JSONException {
        if (data.trim().equals("[DONE]")) return;
        JSONObject e = new JSONObject(data);
        if (e.has("error")) {
            Object err = e.get("error");
            error = err instanceof JSONObject ? ((JSONObject) err).optString("message", err.toString()) : String.valueOf(err);
            return;
        }
        JSONObject pp = e.optJSONObject("prompt_progress");
        if (pp != null && listener != null) {
            long cache = pp.optLong("cache"), total = pp.optLong("total") - cache, done = pp.optLong("processed") - cache;
            if (total > 0) listener.onProgress(Math.max(0, Math.min(total, done)), total);
        }
        JSONArray choices = e.optJSONArray("choices");
        if (choices == null || choices.length() == 0) return;
        JSONObject c = choices.getJSONObject(0);
        if (c.has("finish_reason") && !c.isNull("finish_reason")) finishReason = c.getString("finish_reason");
        JSONObject d = c.optJSONObject("delta");
        if (d == null) return;
        if (d.has("reasoning_content") && !d.isNull("reasoning_content") && listener != null) listener.onThinking();
        if (d.has("content") && !d.isNull("content")) {
            String t = d.getString("content");
            text.append(t);
            if (listener != null && !t.isEmpty()) listener.onText(t);
        }
        JSONArray tc = d.optJSONArray("tool_calls");
        if (tc != null) {
            for (int k = 0; k < tc.length(); k++) {
                JSONObject t = tc.getJSONObject(k);
                int idx = t.optInt("index", k);
                JSONObject call = calls.get(idx);
                if (call == null) {
                    call = new JSONObject().put("id", "call_" + idx).put("type", "function")
                            .put("function", new JSONObject().put("name", "").put("arguments", ""));
                    calls.put(idx, call);
                    args.put(idx, new StringBuilder());
                }
                if (t.has("id") && !t.isNull("id")) call.put("id", t.getString("id"));
                JSONObject f = t.optJSONObject("function");
                if (f != null) {
                    JSONObject cf = call.getJSONObject("function");
                    if (f.has("name") && !f.isNull("name")) cf.put("name", cf.optString("name") + f.getString("name"));
                    if (f.has("arguments") && !f.isNull("arguments")) args.get(idx).append(f.getString("arguments"));
                }
            }
        }
    }

    public String text() {
        return text.toString();
    }

    public List<JSONObject> toolCalls() throws JSONException {
        List<JSONObject> out = new ArrayList<>();
        for (Integer k : calls.keySet()) {
            JSONObject c = calls.get(k);
            c.getJSONObject("function").put("arguments", args.get(k).toString());
            out.add(c);
        }
        return out;
    }

    /** The assistant message to append to the history. */
    public JSONObject message() throws JSONException {
        JSONObject m = new JSONObject().put("role", "assistant").put("content", text.toString());
        List<JSONObject> tc = toolCalls();
        if (!tc.isEmpty()) m.put("tool_calls", new JSONArray(tc));
        return m;
    }
}
