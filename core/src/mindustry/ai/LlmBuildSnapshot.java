package mindustry.ai;

import arc.math.*;
import arc.struct.*;
import arc.util.serialization.*;
import mindustry.content.*;
import mindustry.game.*;
import mindustry.game.Teams.*;
import mindustry.gen.*;
import mindustry.type.*;
import mindustry.world.*;
import mindustry.world.blocks.storage.CoreBlock.*;

import static mindustry.Vars.*;

public class LlmBuildSnapshot{
    public int schemaVersion = 1;
    public long requestId;
    public long tick;
    public int width, height;
    public int team;
    public int wave;
    public float waveTime;
    public int remainingPlanCapacity;

    public Seq<CoreView> cores = new Seq<>();
    public Seq<BuildingView> buildings = new Seq<>();
    public Seq<PlanView> queuedPlans = new Seq<>();
    public int[] spawnTiles = {};

    public String defaultFloor;
    public OrderedMap<String, int[]> floorOverrides = new OrderedMap<>();
    public OrderedMap<String, int[]> staticBlocks = new OrderedMap<>();
    public OrderedMap<String, int[]> ores = new OrderedMap<>();
    public OrderedMap<String, int[]> wallOres = new OrderedMap<>();
    public int[] deepLiquidTiles = {};

    public Seq<BlockView> availableBlocks = new Seq<>();

    public static LlmBuildSnapshot capture(TeamData data, long requestId){
        LlmBuildSnapshot out = new LlmBuildSnapshot();
        out.requestId = requestId;
        out.tick = (long)state.tick;
        out.width = world.width();
        out.height = world.height();
        out.team = data.team.id;
        out.wave = state.wave;
        out.waveTime = state.wavetime;
        out.remainingPlanCapacity = Math.max(0, LlmBuildAI.maxQueuedPlans - data.plans.size);

        ObjectIntMap<String> floorCounts = new ObjectIntMap<>();
        for(Tile tile : world.tiles){
            floorCounts.increment(tile.floor().name);
        }

        String defaultFloor = null;
        int defaultCount = -1;
        for(ObjectIntMap.Entry<String> entry : floorCounts){
            if(entry.value > defaultCount || (entry.value == defaultCount && (defaultFloor == null || entry.key.compareTo(defaultFloor) < 0))){
                defaultFloor = entry.key;
                defaultCount = entry.value;
            }
        }
        out.defaultFloor = defaultFloor;

        ObjectMap<String, IntSeq> floors = new ObjectMap<>(), blocks = new ObjectMap<>(), surfaceOres = new ObjectMap<>(), walls = new ObjectMap<>();
        IntSeq deep = new IntSeq();
        for(Tile tile : world.tiles){
            int packed = pack(tile.x, tile.y, out.width);
            if(!tile.floor().name.equals(defaultFloor)) add(floors, tile.floor().name, packed);
            if(tile.build == null && !tile.block().isAir()) add(blocks, tile.block().name, packed);
            if(tile.wallDrop() != null){
                add(walls, tile.wallDrop().name, packed);
            }else if(tile.drop() != null){
                add(surfaceOres, tile.drop().name, packed);
            }
            if(tile.floor().isDeep()) deep.add(packed);
        }
        out.floorOverrides = ordered(floors);
        out.staticBlocks = ordered(blocks);
        out.ores = ordered(surfaceOres);
        out.wallOres = ordered(walls);
        deep.sort();
        out.deepLiquidTiles = deep.toArray();

        if(spawner != null){
            IntSeq spawns = new IntSeq();
            for(Tile tile : spawner.getSpawns()){
                spawns.add(pack(tile.x, tile.y, out.width));
            }
            spawns.sort();
            out.spawnTiles = spawns.toArray();
        }

        for(TeamData teamData : state.teams.getActive()){
            for(CoreBuild core : teamData.cores){
                CoreView view = new CoreView();
                view.team = core.team.id;
                view.x = core.tileX();
                view.y = core.tileY();
                view.block = core.block.name;
                view.itemCapacity = core.storageCapacity;
                view.items = items(core);
                out.cores.add(view);
            }
        }
        out.cores.sort((a, b) -> Integer.compare(pack(a.x, a.y, out.width), pack(b.x, b.y, out.width)));

        for(Building build : Groups.build){
            BuildingView view = new BuildingView();
            view.team = build.team.id;
            view.x = build.tileX();
            view.y = build.tileY();
            view.block = build.block.name;
            view.size = build.block.size;
            view.rotation = build.rotation;
            view.healthFraction = Mathf.clamp(build.healthf());
            view.efficiency = build.efficiency;
            view.items = items(build);
            if(build.liquids != null){
                build.liquids.each((liquid, amount) -> {
                    if(amount > 0f) view.liquids.put(liquid.name, amount);
                });
            }
            if(build.power != null){
                view.powerStatus = build.power.status;
                if(build.power.graph != null) view.powerBalance = build.power.graph.getPowerBalance();
            }
            out.buildings.add(view);
        }
        out.buildings.sort((a, b) -> Integer.compare(pack(a.x, a.y, out.width), pack(b.x, b.y, out.width)));

        int queueIndex = 0;
        for(BlockPlan plan : data.plans){
            PlanView view = new PlanView();
            view.queueIndex = queueIndex++;
            view.block = plan.block.name;
            view.x = plan.x;
            view.y = plan.y;
            view.rotation = plan.rotation;
            view.removed = plan.removed;
            out.queuedPlans.add(view);
        }

        for(Block block : content.blocks()){
            if(!block.canBeBuilt() || !block.isPlaceable() || !block.environmentBuildable() || state.rules.isBanned(block)) continue;
            BlockView view = new BlockView();
            view.name = block.name;
            view.size = block.size;
            view.category = block.category.name();
            for(ItemStack stack : block.requirements){
                view.requirements.put(stack.item.name, stack.amount);
            }
            view.solid = block.solid;
            view.requiresWater = block.requiresWater;
            view.placeableLiquid = block.placeableLiquid;
            view.configurable = block.configurable;
            out.availableBlocks.add(view);
        }
        out.availableBlocks.sort((a, b) -> a.name.compareTo(b.name));
        return out;
    }

    private static IntValues items(Building build){
        IntValues out = new IntValues();
        if(build.items != null){
            build.items.each((item, amount) -> {
                if(amount > 0) out.put(item.name, amount);
            });
        }
        return out;
    }

    private static void add(ObjectMap<String, IntSeq> groups, String name, int packed){
        groups.get(name, IntSeq::new).add(packed);
    }

    private static OrderedMap<String, int[]> ordered(ObjectMap<String, IntSeq> groups){
        Seq<String> names = groups.keys().toSeq().sort();
        OrderedMap<String, int[]> out = new OrderedMap<>();
        for(String name : names){
            IntSeq values = groups.get(name);
            values.sort();
            out.put(name, values.toArray());
        }
        return out;
    }

    private static int pack(int x, int y, int width){
        return x + y * width;
    }

    public static class CoreView{
        public int team, x, y;
        public String block;
        public int itemCapacity;
        public IntValues items = new IntValues();
    }

    public static class BuildingView{
        public int team, x, y;
        public String block;
        public int size, rotation;
        public float healthFraction, efficiency;
        public IntValues items = new IntValues();
        public FloatValues liquids = new FloatValues();
        public Float powerStatus, powerBalance;
    }

    public static class PlanView{
        public int queueIndex;
        public String block;
        public int x, y, rotation;
        public boolean removed;
    }

    public static class BlockView{
        public String name;
        public int size;
        public String category;
        public IntValues requirements = new IntValues();
        public boolean solid, requiresWater, placeableLiquid, configurable;
    }

    public static class IntValues implements Json.JsonSerializable{
        private final ObjectIntMap<String> values = new ObjectIntMap<>();

        public void put(String name, int value){
            values.put(name, value);
        }

        @Override
        public void write(Json json){
            Seq<String> names = values.keys().toSeq().sort();
            for(String name : names) json.writeValue(name, values.get(name));
        }

        @Override
        public void read(Json json, JsonValue data){
            values.clear();
            for(JsonValue value = data.child; value != null; value = value.next) values.put(value.name, value.asInt());
        }
    }

    public static class FloatValues implements Json.JsonSerializable{
        private final ObjectFloatMap<String> values = new ObjectFloatMap<>();

        public void put(String name, float value){
            values.put(name, value);
        }

        @Override
        public void write(Json json){
            Seq<String> names = values.keys().toSeq().sort();
            for(String name : names) json.writeValue(name, values.get(name, 0f));
        }

        @Override
        public void read(Json json, JsonValue data){
            values.clear();
            for(JsonValue value = data.child; value != null; value = value.next) values.put(value.name, value.asFloat());
        }
    }
}
