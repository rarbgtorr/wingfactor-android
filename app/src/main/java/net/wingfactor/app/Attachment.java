package net.wingfactor.app;

import org.json.JSONObject;

final class Attachment {
    final String name;
    final String type;
    final byte[] data;

    Attachment(String name, String type, byte[] data) {
        this.name = name;
        this.type = type;
        this.data = data;
    }

    JSONObject descriptor() {
        return Json.of("name", name, "size", data.length, "type", type);
    }
}
