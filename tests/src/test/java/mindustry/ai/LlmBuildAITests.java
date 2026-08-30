package mindustry.ai;

import arc.*;
import arc.backend.headless.*;
import arc.files.*;
import arc.func.*;
import arc.mock.*;
import arc.struct.*;
import arc.util.*;
import arc.util.serialization.*;
import mindustry.*;
import mindustry.content.*;
import mindustry.core.*;
import mindustry.core.GameState.*;
import mindustry.game.*;
import mindustry.game.Teams.*;
import mindustry.gen.*;
import mindustry.net.*;
import mindustry.world.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.*;

import static mindustry.Vars.*;
import static org.junit.jupiter.api.Assertions.*;

@Execution(ExecutionMode.SAME_THREAD)
public class LlmBuildAITests{
    private static boolean initialized;

    @BeforeAll
    static void initialize(){
        if(initialized) return;
        initialized = true;
        if(content == null || content.blocks().isEmpty()){
            boolean[] ready = {false};
            Throwable[] failure = {null};
            ApplicationCore core = new ApplicationCore(){
                @Override
                public void setup(){
                    Vars.loadLocales = false;
                    headless = true;
                    net = new Net(null);
                    tree = new FileTree();
                    Vars.init();
                    content.createBaseContent();
                    content.init();
                }

                @Override
                public void init(){
                    super.init();
                    ready[0] = true;
                }
            };
            new HeadlessApplication(core, error -> failure[0] = error);
            while(!ready[0]){
                if(failure[0] != null) fail(failure[0]);
                try{
                    Thread.sleep(5L);
                }catch(InterruptedException error){
                    throw new RuntimeException(error);
                }
            }
            Core.app.exit();
        }
        Core.app = new MockApplication();
    }

    @BeforeEach
    void reset(){
        Groups.clear();
        state = new GameState();
        state.rules = new Rules();
        state.set(State.playing);
        world = new World(){
            @Override
            public float getDarkness(int x, int y){
                return 0f;
            }
        };
        spawner = new WaveSpawner();
        Time.time = 0f;
    }

    @Test
    void snapshotContainsCompactDeterministicWorldState(){
        loadWorld(16, 16);
        world.tile(1, 1).setFloor(Blocks.water.asFloor());
        world.tile(1, 2).setFloor(Blocks.deepwater.asFloor());
        world.tile(2, 2).setOverlay(Blocks.oreCopper);
        world.tile(3, 3).setBlock(Blocks.stoneWall);
        world.tile(3, 4).setBlock(Blocks.graphiticWall);
        world.tile(4, 4).setOverlay(Blocks.spawn);
        world.tile(6, 6).setBlock(Blocks.coreShard, Team.sharded);
        world.tile(12, 12).setBlock(Blocks.coreShard, Team.crux);

        TeamData data = state.teams.get(Team.sharded);
        data.plans.addLast(new BlockPlan(8, 8, (short)1, Blocks.conveyor, null));
        LlmBuildSnapshot snapshot = LlmBuildSnapshot.capture(data, 7L);
        String json = LlmApiClient.serializeSnapshot(snapshot);
        Jval root = Jval.read(json);

        assertEquals(1, root.getInt("schemaVersion", 0));
        assertEquals(7L, root.getLong("requestId", -1L));
        assertEquals("stone", root.getString("defaultFloor"));
        assertTrue(root.get("floorOverrides").get(Blocks.water.name).isArray());
        assertTrue(root.get("floorOverrides").get(Blocks.deepwater.name).isArray());
        assertTrue(root.get("ores").get("copper").isArray());
        assertTrue(root.get("wallOres").get("graphite").isArray());
        assertTrue(root.get("staticBlocks").get("stone-wall").isArray());
        assertTrue(root.get("spawnTiles").isArray());
        assertTrue(root.get("deepLiquidTiles").isArray());
        assertEquals(2, root.get("cores").asArray().size);
        assertTrue(root.get("buildings").asArray().size >= 2);
        assertTrue(root.get("buildings").asArray().first().get("powerStatus").isNull());
        assertEquals("conveyor", root.get("queuedPlans").asArray().first().getString("block"));
        assertTrue(snapshot.availableBlocks.contains(view -> view.name.equals("conveyor")));
        assertFalse(json.contains("\"items\":["));
    }

    @Test
    void requestUsesCurrentStructuredOutputContract(){
        LlmBuildSnapshot snapshot = new LlmBuildSnapshot();
        snapshot.requestId = 4L;
        String request = new LlmApiClient("https://example.invalid", "secret", "test-model").buildRequest(snapshot);
        Jval root = Jval.read(request);
        Jval format = root.get("text").get("format");

        assertEquals("test-model", root.getString("model"));
        assertFalse(root.getBool("store", true));
        assertEquals(12_000, root.getInt("max_output_tokens", 0));
        assertEquals("json_schema", format.getString("type"));
        assertTrue(format.getBool("strict", false));
        assertEquals(256, format.get("schema").get("properties").get("builds").getInt("maxItems", 0));
        assertTrue(root.getString("input").contains("\"requestId\":4"));
        assertFalse(request.contains("secret"));
    }

    @Test
    void responsesFixtureParsesAndFailuresAreRejected(){
        LlmApiClient client = new LlmApiClient("https://example.invalid", "secret", "test-model");
        String fixture = """
            {"status":"completed","output":[{"type":"reasoning"},{"type":"message","content":[{"type":"output_text","text":"{\\\"requestId\\\":9,\\\"builds\\\":[{\\\"block\\\":\\\"conveyor\\\",\\\"x\\\":2,\\\"y\\\":3,\\\"rotation\\\":1}]}"}]}]}
            """;
        LlmBuildBatch parsed = client.parseResponse(fixture, 200);
        assertEquals(9L, parsed.requestId);
        assertEquals("conveyor", parsed.builds.first().block);
        assertThrows(IllegalArgumentException.class, () -> client.parseResponse("{\"status\":\"incomplete\",\"output\":[]}", 200));
        assertThrows(IllegalArgumentException.class, () -> client.parseResponse("{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"refusal\",\"refusal\":\"no\"}]}]}", 200));
        assertThrows(IllegalArgumentException.class, () -> client.parseResponse("{}", 429));
        assertThrows(RuntimeException.class, () -> client.parseResponse("not-json", 200));
    }

    @Test
    void missingConfigurationFailsWithoutStartingTransport(){
        boolean[] succeeded = {false}, failed = {false};
        new LlmApiClient("https://example.invalid", null, null).request(new LlmBuildSnapshot(),
            batch -> succeeded[0] = true,
            error -> failed[0] = true);
        assertFalse(succeeded[0]);
        assertTrue(failed[0]);
    }

    @Test
    void plannerIntervalAndBacklogBehaviorAreFixed(){
        loadWorld(20, 20);
        TeamData data = state.teams.get(Team.sharded);
        data.plans.addLast(new BlockPlan(2, 2, (short)0, Blocks.conveyor, null));
        FakeClient client = new FakeClient();
        LlmBuildAI ai = new LlmBuildAI(data, client);

        assertEquals(600f, ai.planInterval());
        assertTrue(ai.shouldPlan());
        Time.time = 599f;
        ai.update();
        assertEquals(0, client.requests);
        Time.time = 600f;
        ai.update();
        assertEquals(1, client.requests);
        client.succeed(batch(client.snapshot.requestId));
        Time.time = 1200f;
        ai.update();
        assertEquals(2, client.requests);
    }

    @Test
    void vanillaPlannerStillWaitsForAnEmptyQueue(){
        loadWorld(20, 20);
        TeamData data = state.teams.get(Team.sharded);
        data.plans.addLast(new BlockPlan(2, 2, (short)0, Blocks.conveyor, null));
        CountingBaseBuilderAI ai = new CountingBaseBuilderAI(data);
        Time.time = 600f;
        ai.update();
        assertEquals(0, ai.plans);
        data.plans.clear();
        ai.update();
        assertEquals(1, ai.plans);
    }

    @Test
    void slowRequestCannotOverlapAndFailureClearsIt(){
        loadWorld(20, 20);
        TeamData data = state.teams.get(Team.sharded);
        FakeClient client = new FakeClient();
        LlmBuildAI ai = new LlmBuildAI(data, client);

        ai.planBuilds();
        ai.planBuilds();
        assertEquals(1, client.requests);
        client.fail(new RuntimeException("offline"));
        ai.planBuilds();
        assertEquals(2, client.requests);
    }

    @Test
    void longOrderedBatchIsAcceptedBeyondLegacyThirtyTwoLimit(){
        loadWorld(90, 30);
        TeamData data = state.teams.get(Team.sharded);
        FakeClient client = new FakeClient();
        LlmBuildAI ai = new LlmBuildAI(data, client);
        ai.planBuilds();

        LlmBuildBatch batch = batch(client.snapshot.requestId);
        for(int x = 5; x < 65; x++) batch.builds.add(new LlmBuildBatch.LlmBuild("conveyor", x, 10, 0));
        client.succeed(batch);

        assertEquals(60, data.plans.size);
        int x = 5;
        for(BlockPlan plan : data.plans) assertEquals(x++, plan.x);
    }

    @Test
    void responseAndQueueLimitsAreEnforced(){
        loadWorld(360, 30);
        TeamData data = state.teams.get(Team.sharded);
        FakeClient client = new FakeClient();
        LlmBuildAI ai = new LlmBuildAI(data, client);
        ai.planBuilds();
        LlmBuildBatch oversized = batch(client.snapshot.requestId);
        for(int x = 1; x <= 300; x++) oversized.builds.add(new LlmBuildBatch.LlmBuild("conveyor", x, 10, 0));
        client.succeed(oversized);
        assertEquals(256, data.plans.size);

        data.plans.clear();
        for(int i = 0; i < 2040; i++) data.plans.addLast(new BlockPlan(1, 1, (short)0, Blocks.conveyor, null));
        ai.planBuilds();
        assertEquals(8, client.snapshot.remainingPlanCapacity);
        LlmBuildBatch capacity = batch(client.snapshot.requestId);
        for(int x = 300; x < 320; x++) capacity.builds.add(new LlmBuildBatch.LlmBuild("conveyor", x, 20, 0));
        client.succeed(capacity);
        assertEquals(2048, data.plans.size);
    }

    @Test
    void invalidOccupiedPathAndSpawnPlacementsAreSkippedIndividually(){
        loadWorld(100, 40);
        world.tile(20, 20).setBlock(Blocks.router, Team.sharded);
        world.tile(30, 20).setOverlay(Blocks.spawn);
        TeamData data = state.teams.get(Team.sharded);
        data.plans.addLast(new BlockPlan(10, 20, (short)0, Blocks.conveyor, null));
        FakeClient client = new FakeClient();
        LlmBuildAI ai = new LlmBuildAI(data, client);
        ai.path.add(arc.math.geom.Point2.pack(40, 20));
        ai.planBuilds();

        LlmBuildBatch response = batch(client.snapshot.requestId);
        response.builds.add(new LlmBuildBatch.LlmBuild("does-not-exist", 2, 2, 0));
        response.builds.add(new LlmBuildBatch.LlmBuild("stone-wall", 50, 20, 0));
        response.builds.add(new LlmBuildBatch.LlmBuild("conveyor", -1, 2, 0));
        response.builds.add(new LlmBuildBatch.LlmBuild("conveyor", 10, 20, 0));
        response.builds.add(new LlmBuildBatch.LlmBuild("conveyor", 20, 20, 0));
        response.builds.add(new LlmBuildBatch.LlmBuild("router", 40, 20, 0));
        response.builds.add(new LlmBuildBatch.LlmBuild("router", 60, 20, 0));
        response.builds.add(new LlmBuildBatch.LlmBuild("conveyor", 80, 20, 5));
        client.succeed(response);

        assertEquals(2, data.plans.size);
        assertEquals(80, data.plans.last().x);
        assertEquals(1, data.plans.last().rotation);
    }

    @Test
    void completeFootprintsCannotOverlapPlansOrBatchEntries(){
        loadWorld(60, 40);
        TeamData data = state.teams.get(Team.sharded);
        data.plans.addLast(new BlockPlan(30, 20, (short)0, Blocks.copperWallLarge, null));
        FakeClient client = new FakeClient();
        LlmBuildAI ai = new LlmBuildAI(data, client);
        ai.planBuilds();

        LlmBuildBatch response = batch(client.snapshot.requestId);
        response.builds.add(new LlmBuildBatch.LlmBuild("copper-wall-large", 20, 20, 0));
        response.builds.add(new LlmBuildBatch.LlmBuild("copper-wall-large", 21, 20, 0));
        response.builds.add(new LlmBuildBatch.LlmBuild("copper-wall-large", 31, 20, 0));
        client.succeed(response);

        assertEquals(2, data.plans.size);
        assertEquals(20, data.plans.last().x);
    }

    @Test
    void occupiedAndStaleWorldResponsesAreIgnored(){
        loadWorld(50, 30);
        TeamData data = state.teams.get(Team.sharded);
        FakeClient occupiedClient = new FakeClient();
        LlmBuildAI occupiedAi = new LlmBuildAI(data, occupiedClient);
        occupiedAi.planBuilds();
        world.tile(15, 15).setBlock(Blocks.copperWall, Team.sharded);
        LlmBuildBatch occupied = batch(occupiedClient.snapshot.requestId);
        occupied.builds.add(new LlmBuildBatch.LlmBuild("conveyor", 15, 15, 0));
        occupiedClient.succeed(occupied);
        assertTrue(data.plans.isEmpty());

        FakeClient staleClient = new FakeClient();
        LlmBuildAI staleAi = new LlmBuildAI(data, staleClient);
        staleAi.planBuilds();
        state.tick += 1201;
        LlmBuildBatch stale = batch(staleClient.snapshot.requestId);
        stale.builds.add(new LlmBuildBatch.LlmBuild("conveyor", 25, 15, 0));
        staleClient.succeed(stale);
        assertTrue(data.plans.isEmpty());

        FakeClient worldClient = new FakeClient();
        LlmBuildAI worldAi = new LlmBuildAI(data, worldClient);
        worldAi.planBuilds();
        state.teams = new Teams();
        worldClient.succeed(batch(worldClient.snapshot.requestId));
        assertTrue(data.plans.isEmpty());
    }

    @Test
    void wrongRequestIdIsIgnoredAndRequestCanRecover(){
        loadWorld(30, 30);
        TeamData data = state.teams.get(Team.sharded);
        FakeClient client = new FakeClient();
        LlmBuildAI ai = new LlmBuildAI(data, client);
        ai.planBuilds();
        LlmBuildBatch wrong = batch(client.snapshot.requestId + 1L);
        wrong.builds.add(new LlmBuildBatch.LlmBuild("conveyor", 10, 10, 0));
        client.succeed(wrong);
        assertTrue(data.plans.isEmpty());

        ai.planBuilds();
        assertEquals(2, client.requests);
    }

    private static void loadWorld(int width, int height){
        world.loadGenerator(width, height, tiles -> {
            for(int x = 0; x < width; x++){
                for(int y = 0; y < height; y++){
                    tiles.set(x, y, new Tile(x, y, Blocks.stone, Blocks.air, Blocks.air));
                }
            }
        });
    }

    private static LlmBuildBatch batch(long requestId){
        LlmBuildBatch batch = new LlmBuildBatch();
        batch.requestId = requestId;
        return batch;
    }

    private static class FakeClient implements LlmBuildAI.Client{
        int requests;
        LlmBuildSnapshot snapshot;
        Cons<LlmBuildBatch> success;
        Cons<Throwable> failure;

        @Override
        public void request(LlmBuildSnapshot snapshot, Cons<LlmBuildBatch> success, Cons<Throwable> failure){
            requests++;
            this.snapshot = snapshot;
            this.success = success;
            this.failure = failure;
        }

        void succeed(LlmBuildBatch batch){
            success.get(batch);
        }

        void fail(Throwable error){
            failure.get(error);
        }
    }

    private static class CountingBaseBuilderAI extends BaseBuilderAI{
        int plans;

        CountingBaseBuilderAI(TeamData data){
            super(data);
        }

        @Override
        protected void planBuilds(){
            plans++;
        }
    }
}
