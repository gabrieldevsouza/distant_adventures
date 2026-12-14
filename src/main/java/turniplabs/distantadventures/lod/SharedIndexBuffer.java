package turniplabs.distantadventures.lod;

import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL41;

import java.nio.IntBuffer;

/**
 * Shared static OpenGL Element Buffer Object (EBO) for indexed quad rendering.
 * Contains the repeating index sequence: [0, 1, 2,  0, 2, 3,   4, 5, 6,  4, 6, 7, ...]
 * Allows rendering 4-vertex quads as two triangles with zero index duplication and 33% less GPU memory.
 */
public class SharedIndexBuffer {
    private static int ebo = 0;

    // Capacity: 262,144 quads = 1,048,576 vertices = 1,572,864 indices (~6.29 MB)
    public static final int MAX_QUADS = 262144;

    public static synchronized int getEbo() {
        if (ebo == 0) {
            ebo = GL41.glGenBuffers();
            IntBuffer indices = BufferUtils.createIntBuffer(MAX_QUADS * 6);
            for (int i = 0; i < MAX_QUADS; i++) {
                int base = i * 4;
                indices.put(base);
                indices.put(base + 1);
                indices.put(base + 2);
                indices.put(base);
                indices.put(base + 2);
                indices.put(base + 3);
            }
            indices.flip();

            GL41.glBindBuffer(GL41.GL_ELEMENT_ARRAY_BUFFER, ebo);
            GL41.glBufferData(GL41.GL_ELEMENT_ARRAY_BUFFER, indices, GL41.GL_STATIC_DRAW);
            GL41.glBindBuffer(GL41.GL_ELEMENT_ARRAY_BUFFER, 0);
        }
        return ebo;
    }

    public static synchronized void delete() {
        if (ebo != 0) {
            GL41.glDeleteBuffers(ebo);
            ebo = 0;
        }
    }
}
