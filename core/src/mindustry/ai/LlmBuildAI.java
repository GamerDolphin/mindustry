package mindustry.ai;

import arc.*;
import arc.func.*;
import arc.math.geom.*;
import arc.struct.*;
import arc.util.*;
import mindustry.game.Teams.*;
import mindustry.world.*;

import java.nio.charset.*;

import static mindustry.Vars.*;

public class LlmBuildAI extends BaseBuilderAI{
    static final float requestInterval = 60f * 10f;
    static final int maxBuildsPerBatch = 256;
    static final int maxQueuedPlans = 2048;
    static final int maxResponseAgeTicks = 60 * 20;
    static final int maxRequestBytes = 1024 * 1024;

    private boolean requestInFlight;
    private long requestSequence;
    private long activeRequestId = -1L;
    private final Client client;

    public LlmBuildAI(TeamData data){
        this(data, new LlmApiClient());
    }

    public LlmBuildAI(TeamData data, Client client){
        super(data);
        this.client = client;
    }

    @Override
    protected float planInterval(){
        return requestInterval;
    }

    @Override
    protected boolean shouldPlan(){
        return true;
    }

    @Override
    protected void planBuilds(){
        if(requestInFlight) return;

        long captureStart = Time.millis();
        long id = ++requestSequence;
        LlmBuildSnapshot snapshot = LlmBuildSnapshot.capture(data, id);
        int snapshotBytes = LlmApiClient.serializeSnapshot(snapshot).getBytes(StandardCharsets.UTF_8).length;
        Log.debug("[LLM Build AI] captured request @ for team @ in @ ms (@ bytes).", id, data.team.id, Time.timeSinceMillis(captureStart), snapshotBytes);
        if(snapshotBytes > maxRequestBytes){
            Log.warn("[LLM Build AI] skipping request @ for team @: snapshot is @ bytes (request limit @).", id, data.team.id, snapshotBytes, maxRequestBytes);
            return;
        }

        RequestContext context = new RequestContext(data, snapshot);
        requestInFlight = true;
        activeRequestId = id;

        try{
            client.request(snapshot,
                batch -> Core.app.post(() -> finishSuccess(context, batch)),
                error -> Core.app.post(() -> finishFailure(context, error)));
        }catch(Throwable error){
            Core.app.post(() -> finishFailure(context, error));
        }
    }

    private void finishSuccess(RequestContext context, LlmBuildBatch batch){
        if(context.requestId != activeRequestId) return;
        try{
            applyBatch(context, batch);
        }catch(Throwable error){
            Log.err("[LLM Build AI] request @ for team @ could not be applied.", context.requestId, data.team.id);
            Log.debug(Strings.getStackTrace(error));
        }finally{
            finish(context.requestId);
        }
    }

    private void finishFailure(RequestContext context, Throwable error){
        if(context.requestId != activeRequestId) return;
        try{
            if(!(error instanceof LlmApiClient.ConfigurationException)){
                Log.warn("[LLM Build AI] request @ team @ failed after @ ms: @", context.requestId, data.team.id,
                    Time.timeSinceMillis(context.startMillis), sanitize(error));
            }
        }finally{
            finish(context.requestId);
        }
    }

    private void finish(long requestId){
        if(requestId != activeRequestId) return;
        activeRequestId = -1L;
        requestInFlight = false;
    }

    private void applyBatch(RequestContext context, LlmBuildBatch batch){
        if(batch == null || batch.requestId != context.requestId || !state.isPlaying() || state.teams.getOrNull(data.team) != context.data ||
        world.width() != context.width || world.height() != context.height || state.tick < context.startTick || state.tick - context.startTick > maxResponseAgeTicks){
            Log.warn("[LLM Build AI] ignored stale or mismatched request @ for team @.", context.requestId, data.team.id);
            return;
        }

        Seq<LlmBuildBatch.LlmBuild> builds = batch.builds == null ? new Seq<>() : batch.builds;
        IntSet occupied = new IntSet();
        for(BlockPlan plan : data.plans){
            plan.block.iterateTaken(plan.x, plan.y, (x, y) -> occupied.add(Point2.pack(x, y)));
        }

        int accepted = 0;
        int limit = Math.min(builds.size, maxBuildsPerBatch);
        IntSeq footprint = new IntSeq();
        for(int i = 0; i < limit && data.plans.size < maxQueuedPlans; i++){
            LlmBuildBatch.LlmBuild build = builds.get(i);
            if(build == null || build.block == null) continue;
            Block block = content.block(build.block);
            int rotation = Math.floorMod(build.rotation, 4);
            if(block == null || !context.allowedBlocks.contains(build.block) || !world.tiles.in(build.x, build.y) ||
            containsExact(block, build.x, build.y, rotation) || !Build.validPlace(block, data.team, build.x, build.y, rotation)) continue;

            footprint.clear();
            block.iterateTaken(build.x, build.y, (x, y) -> footprint.add(Point2.pack(x, y)));
            boolean invalid = false;
            for(int index = 0; index < footprint.size; index++){
                int position = footprint.get(index);
                if(occupied.contains(position) || (block.solid && path.contains(position))){
                    invalid = true;
                    break;
                }
            }
            Tile tile = world.tile(build.x, build.y);
            if(invalid || tile == null || spawner != null && spawner.getSpawns().contains(spawn -> spawn.within(tile, tilesize * 40f))) continue;

            data.plans.addLast(new BlockPlan(build.x, build.y, (short)rotation, block, null));
            for(int index = 0; index < footprint.size; index++) occupied.add(footprint.get(index));
            accepted++;
        }

        Log.info("[LLM Build AI] request @ team @: @ ms, returned @, accepted @, rejected @.",
            context.requestId, data.team.id, Time.timeSinceMillis(context.startMillis), builds.size, accepted, builds.size - accepted);
    }

    private boolean containsExact(Block block, int x, int y, int rotation){
        for(BlockPlan plan : data.plans){
            if(plan.block == block && plan.x == x && plan.y == y && plan.rotation == rotation) return true;
        }
        return false;
    }

    private static String sanitize(Throwable error){
        if(error == null) return "unknown error";
        String message = error.getMessage();
        if(message == null || message.isBlank()) return error.getClass().getSimpleName();
        return Strings.stripColors(message.replace('\n', ' ').replace('\r', ' '));
    }

    private static class RequestContext{
        final long requestId, startTick, startMillis;
        final int width, height;
        final TeamData data;
        final ObjectSet<String> allowedBlocks = new ObjectSet<>();

        RequestContext(TeamData data, LlmBuildSnapshot snapshot){
            requestId = snapshot.requestId;
            startTick = snapshot.tick;
            startMillis = Time.millis();
            width = snapshot.width;
            height = snapshot.height;
            this.data = data;
            for(LlmBuildSnapshot.BlockView block : snapshot.availableBlocks) allowedBlocks.add(block.name);
        }
    }

    public interface Client{
        void request(LlmBuildSnapshot snapshot, Cons<LlmBuildBatch> success, Cons<Throwable> failure);
    }
}
