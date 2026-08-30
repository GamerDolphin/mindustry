package mindustry.ai;

import arc.func.*;
import arc.util.*;
import arc.util.Http.*;
import arc.util.serialization.*;
import arc.util.serialization.Jval.*;

import java.nio.charset.*;

public class LlmApiClient implements LlmBuildAI.Client{
    static final String defaultUrl = "https://api.openai.com/v1/responses";
    static final int timeoutMillis = 9_000;
    static final int maxResponseBytes = 2 * 1024 * 1024;
    static final int maxOutputTokens = 12_000;
    static final String instructions = """
        You are the build planner for one Mindustry AI team.
        Choose an ordered list of at most 256 exact block placements for builders to
        queue as this ten-second planning decision. A coherent route may contain more
        than 50 placements and may take longer than ten seconds to finish.

        Use only block names in availableBlocks. Coordinates are tile coordinates.
        Echo requestId exactly. Treat queuedPlans as already decided and do not repeat
        them. Return no more than remainingPlanCapacity new placements. Use floor and ore
        data when choosing pumps, drills, water extraction, and resource routes.
        Do not issue unit or combat commands. Do not demolish or configure buildings.
        Avoid static blocks, incompatible deep-liquid tiles, existing buildings, and
        queued plans. Prefer coherent resource, power, transport, production, and
        defensive infrastructure.
        Return only the required JSON object. Return an empty builds array when no
        useful placement is justified.
        """;

    private static boolean configurationLogged;

    private final String url, apiKey, model;

    public LlmApiClient(){
        this(value("MINDUSTRY_LLM_API_URL", defaultUrl), System.getenv("OPENAI_API_KEY"), System.getenv("MINDUSTRY_LLM_MODEL"));
    }

    LlmApiClient(String url, String apiKey, String model){
        this.url = url;
        this.apiKey = apiKey;
        this.model = model;
    }

    @Override
    public void request(LlmBuildSnapshot snapshot, Cons<LlmBuildBatch> success, Cons<Throwable> failure){
        Completion completion = new Completion(success, failure);
        if(blank(apiKey) || blank(model)){
            logConfigurationOnce();
            completion.fail(new ConfigurationException());
            return;
        }

        String requestJson;
        try{
            requestJson = buildRequest(snapshot);
        }catch(Throwable error){
            completion.fail(error);
            return;
        }
        int requestBytes = requestJson.getBytes(StandardCharsets.UTF_8).length;
        if(requestBytes > LlmBuildAI.maxRequestBytes){
            Log.warn("[LLM Build AI] skipping request @: request body is @ bytes (limit @).", snapshot.requestId, requestBytes, LlmBuildAI.maxRequestBytes);
            completion.fail(new IllegalArgumentException("request body exceeds 1 MiB"));
            return;
        }

        Http.post(url, requestJson)
            .header("Authorization", "Bearer " + apiKey)
            .header("Content-Type", "application/json")
            .timeout(timeoutMillis)
            .error(completion::fail)
            .submit(response -> {
                int status = response.getStatus().code;
                if(status < 200 || status >= 300){
                    completion.fail(new IllegalStateException("HTTP status " + status));
                    return;
                }
                long length = response.getContentLength();
                if(length > maxResponseBytes){
                    completion.fail(new IllegalArgumentException("response exceeds 2 MiB"));
                    return;
                }
                byte[] bytes = response.getResult();
                if(bytes.length > maxResponseBytes){
                    completion.fail(new IllegalArgumentException("response exceeds 2 MiB"));
                    return;
                }
                try{
                    LlmBuildBatch batch = parseResponse(new String(bytes, StandardCharsets.UTF_8), status);
                    completion.succeed(batch);
                }catch(Throwable error){
                    completion.fail(error);
                }
            });
    }

    String buildRequest(LlmBuildSnapshot snapshot){
        Jval root = Jval.newObject()
            .put("model", model)
            .put("store", false)
            .put("instructions", instructions)
            .put("input", "Snapshot JSON:\n" + serializeSnapshot(snapshot))
            .put("max_output_tokens", maxOutputTokens);

        Jval placement = Jval.newObject()
            .put("type", "object")
            .put("properties", Jval.newObject()
                .put("block", type("string"))
                .put("x", type("integer"))
                .put("y", type("integer"))
                .put("rotation", Jval.newObject().put("type", "integer").put("minimum", 0).put("maximum", 3)))
            .put("required", array("block", "x", "y", "rotation"))
            .put("additionalProperties", false);

        Jval schema = Jval.newObject()
            .put("type", "object")
            .put("properties", Jval.newObject()
                .put("requestId", type("integer"))
                .put("builds", Jval.newObject()
                    .put("type", "array")
                    .put("maxItems", LlmBuildAI.maxBuildsPerBatch)
                    .put("items", placement)))
            .put("required", array("requestId", "builds"))
            .put("additionalProperties", false);

        root.put("text", Jval.newObject().put("format", Jval.newObject()
            .put("type", "json_schema")
            .put("name", "mindustry_build_batch")
            .put("strict", true)
            .put("schema", schema)));
        return root.toString(Jformat.plain);
    }

    LlmBuildBatch parseResponse(String body, int status){
        if(status < 200 || status >= 300) throw new IllegalArgumentException("HTTP status " + status);
        if(body.getBytes(StandardCharsets.UTF_8).length > maxResponseBytes) throw new IllegalArgumentException("response exceeds 2 MiB");

        Jval root = Jval.read(body);
        if(!"completed".equals(root.getString("status", ""))) throw new IllegalArgumentException("response was not completed");
        Jval output = root.get("output");
        if(output == null || !output.isArray()) throw new IllegalArgumentException("response has no output array");

        String text = null;
        for(Jval item : output.asArray()){
            if(!item.isObject() || !"message".equals(item.getString("type", ""))) continue;
            Jval content = item.get("content");
            if(content == null || !content.isArray()) continue;
            for(Jval part : content.asArray()){
                String type = part.getString("type", "");
                if("refusal".equals(type)) throw new IllegalArgumentException("model refused the request");
                if(text == null && "output_text".equals(type)) text = part.getString("text", null);
            }
        }
        if(text == null) throw new IllegalArgumentException("response has no output_text");

        Json json = new Json();
        json.setIgnoreUnknownFields(false);
        LlmBuildBatch batch = json.fromJson(LlmBuildBatch.class, text);
        if(batch == null) throw new IllegalArgumentException("empty build batch");
        if(batch.builds == null) batch.builds = new arc.struct.Seq<>();
        return batch;
    }

    static String serializeSnapshot(LlmBuildSnapshot snapshot){
        Json json = new Json();
        json.setOutputType(JsonWriter.OutputType.json);
        json.setUsePrototypes(false);
        return json.toJson(snapshot, LlmBuildSnapshot.class);
    }

    private static Jval type(String name){
        return Jval.newObject().put("type", name);
    }

    private static Jval array(String... values){
        Jval array = Jval.newArray();
        for(String value : values) array.add(value);
        return array;
    }

    private static String value(String name, String fallback){
        String value = System.getenv(name);
        return blank(value) ? fallback : value;
    }

    private static boolean blank(String value){
        return value == null || value.isBlank();
    }

    private static synchronized void logConfigurationOnce(){
        if(configurationLogged) return;
        configurationLogged = true;
        Log.warn("[LLM Build AI] unavailable: OPENAI_API_KEY and MINDUSTRY_LLM_MODEL must both be set.");
    }

    static class ConfigurationException extends IllegalStateException{
        ConfigurationException(){
            super("LLM build AI is not configured");
        }
    }

    private static class Completion{
        final Cons<LlmBuildBatch> success;
        final Cons<Throwable> failure;
        boolean completed;

        Completion(Cons<LlmBuildBatch> success, Cons<Throwable> failure){
            this.success = success;
            this.failure = failure;
        }

        synchronized void succeed(LlmBuildBatch batch){
            if(completed) return;
            completed = true;
            success.get(batch);
        }

        synchronized void fail(Throwable error){
            if(completed) return;
            completed = true;
            failure.get(error);
        }
    }
}
