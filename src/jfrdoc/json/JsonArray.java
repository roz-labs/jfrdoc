package jfrdoc.json;

import java.util.ArrayList;
import java.util.List;

/** Minimal JSON array counterpart to {@link JsonObject}. */
public final class JsonArray {

    private final List<Object> values = new ArrayList<>();

    public JsonArray put(Object value) {
        values.add(value == null ? JsonObject.NULL : value);
        return this;
    }

    public int length() {
        return values.size();
    }

    public boolean isEmpty() {
        return values.isEmpty();
    }

    public Object get(int index) {
        return values.get(index);
    }

    @Override
    public String toString() {
        var sb = new StringBuilder();
        JsonWriter.write(sb, this, 0, 0);
        return sb.toString();
    }

    List<Object> values() {
        return values;
    }
}
