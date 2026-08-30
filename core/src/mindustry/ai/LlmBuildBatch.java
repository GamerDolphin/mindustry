package mindustry.ai;

import arc.struct.*;

public class LlmBuildBatch{
    public long requestId;
    public Seq<LlmBuild> builds = new Seq<>();

    public static class LlmBuild{
        public String block;
        public int x;
        public int y;
        public int rotation;

        public LlmBuild(){}

        public LlmBuild(String block, int x, int y, int rotation){
            this.block = block;
            this.x = x;
            this.y = y;
            this.rotation = rotation;
        }
    }
}
