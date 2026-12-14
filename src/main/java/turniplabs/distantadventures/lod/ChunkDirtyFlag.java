package turniplabs.distantadventures.lod;

/**
 * Duck interface injected onto BTA's Chunk by ChunkMixin for O(1) zero-allocation
 * dirty-queue deduplication during bulk worldgen/decoration block writes.
 */
public interface ChunkDirtyFlag {
    boolean distantAdventures$isDirtyQueued();
    void distantAdventures$setDirtyQueued(boolean queued);
}
