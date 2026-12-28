package io.github.robertncl.pdflib;

import java.util.Arrays;

/** A color of a {@link ColorSpace}, to draw with: see {@link SpotColor}, {@link LabColors} and {@link IccProfile}. */
public final class SpaceColor implements Paint {

    private final ColorSpace space;
    private final double[] components;

    SpaceColor(ColorSpace space, double... components) {
        this.space = space;
        this.components = components;
    }

    public ColorSpace getSpace() {
        return space;
    }

    @Override
    public double[] components() {
        return components.clone();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof SpaceColor c && space == c.space && Arrays.equals(components, c.components);
    }

    @Override
    public int hashCode() {
        return 31 * System.identityHashCode(space) + Arrays.hashCode(components);
    }

    @Override
    public String toString() {
        return space + " " + Arrays.toString(components);
    }
}
