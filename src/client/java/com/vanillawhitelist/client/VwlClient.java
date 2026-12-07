package com.vanillawhitelist.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.vanillawhitelist.net.UiActionPayload;
import com.vanillawhitelist.net.UiOpenPayload;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;

public final class VwlClient implements ClientModInitializer {

    @Override
    public void onInitializeClient() {
        ClientPlayNetworking.registerGlobalReceiver(UiOpenPayload.TYPE, (payload, context) ->
                context.client().execute(() -> {
                    String kind = kindOf(payload.json());
                    if ("guild".equals(kind)) {
                        if (context.client().screen instanceof GuildScreen screen) {
                            screen.update(payload.json());
                        } else {
                            context.client().setScreen(new GuildScreen(payload.json()));
                        }
                    } else if (context.client().screen instanceof TitleScreen screen) {
                        screen.update(payload.json());
                    } else {
                        context.client().setScreen(new TitleScreen(payload.json()));
                    }
                }));
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            if (!ClientPlayNetworking.canSend(UiActionPayload.TYPE)) return;
            JsonObject hello = new JsonObject();
            hello.addProperty("action", "hello");
            ClientPlayNetworking.send(new UiActionPayload(hello.toString()));
        });
    }

    private static String kindOf(String json) {
        try {
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            return root.has("kind") ? root.get("kind").getAsString() : "titles";
        } catch (RuntimeException e) {
            return "titles";
        }
    }
}
