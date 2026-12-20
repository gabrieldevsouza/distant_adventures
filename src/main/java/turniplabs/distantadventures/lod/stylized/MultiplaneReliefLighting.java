package turniplabs.distantadventures.lod.stylized;

/**
 * Terrain-profile lighting for the Multiplane impostor mesh.
 *
 * The ring provides only a tangential height derivative, not a full heightfield
 * normal. Blend the estimated slope lighting with the cylindrical side-lighting
 * proxy. Approximate local concavity from neighbouring heights relative to the
 * tangent plane, using the already sampled, unboosted terrain data.
 */
final class MultiplaneReliefLighting {
    private static final int HORIZON_STEPS = 4;
    private static final float AO_STRENGTH = 0.20f;
    private static final float PROFILE_WEIGHT = 0.50f;

    private MultiplaneReliefLighting() {}

    static void compute(float[] heights, boolean[] land, double radius, float[] shade, float[] ao) {
        int count = heights.length;
        double angleStep = 2.0 * Math.PI / count;
        double spacing = radius * angleStep;

        for (int i = 0; i < count; i++) {
            double angle = i * angleStep;
            double sin = Math.sin(angle);
            double cos = Math.cos(angle);
            // BTA-style side shading, smoothly interpolated on a cylinder.
            double side = 0.6 + 0.2 * sin * sin;
            double slopeShade = 1.0;
            ao[i] = 1.0f;

            int prev = (i + count - 1) % count;
            int next = (i + 1) % count;
            if (spacing > 0.0 && validLand(heights, land, i)
                    && validLand(heights, land, prev) && validLand(heights, land, next)) {
                double slope = (heights[next] - heights[prev]) / (2.0 * spacing);
                // Only the tangential component is observed; do not invent a radial slope.
                double gx = -sin * slope;
                double gz = cos * slope;
                double gx2 = gx * gx;
                double gz2 = gz * gz;
                slopeShade = (1.0 + 0.6 * gx2 + 0.8 * gz2) / (1.0 + gx2 + gz2);

                double left = horizonResidual(heights, land, i, -1, spacing, slope);
                double right = horizonResidual(heights, land, i, 1, spacing, slope);
                // Two-direction visibility proxy, not full hemispherical AO.
                // Tilt/constant-slope terrain has no residual self-occlusion.
                double visible = 0.5 * (1.0 / (1.0 + left * left) + 1.0 / (1.0 + right * right));
                ao[i] = (float) (1.0 - AO_STRENGTH * (1.0 - visible));
            }
            // A ribbon represents both exposed terrain tops and sides. A flat
            // profile retains some side shade; uncertain/coastal data stays neutral
            // with respect to relief and AO, rather than creating a dark rim.
            shade[i] = (float) (side + PROFILE_WEIGHT * (slopeShade - side));
        }
    }

    private static boolean validLand(float[] heights, boolean[] land, int i) {
        return land[i] && Float.isFinite(heights[i]);
    }

    private static double horizonResidual(float[] heights, boolean[] land, int center,
                                          int sign, double spacing, double slope) {
        int count = heights.length;
        double maxResidual = 0.0;
        for (int step = 1; step <= HORIZON_STEPS && step < count / 2; step++) {
            int j = (center + sign * step + count) % count;
            // Missing data and oceans are not occluders. Do not bridge them.
            if (!validLand(heights, land, j)) break;
            double distance = spacing * step;
            double residual = heights[j] - heights[center] - slope * sign * distance;
            maxResidual = Math.max(maxResidual, residual / distance);
        }
        return maxResidual;
    }
}
