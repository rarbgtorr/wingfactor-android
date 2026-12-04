package net.wingfactor.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;

final class Json {
    static JSONObject of(Object... fields) {
        JSONObject object = new JSONObject();
        try {
            for (int i = 0; i < fields.length; i += 2) {
                object.put((String) fields[i], fields[i + 1] == null ? JSONObject.NULL : fields[i + 1]);
            }
            return object;
        } catch (JSONException error) {
            throw new IllegalArgumentException("Invalid request data", error);
        }
    }

    static List<JSONObject> rows(JSONArray array) {
        List<JSONObject> result = new ArrayList<>();
        if (array != null) {
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item != null) result.add(item);
            }
        }
        return result;
    }

    static String string(JSONObject row, String key) {
        return row == null || row.isNull(key) ? "" : row.optString(key);
    }

    private Json() {}
}
