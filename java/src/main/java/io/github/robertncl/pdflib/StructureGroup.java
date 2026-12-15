package io.github.robertncl.pdflib;

import java.util.Deque;

/**
 * An open structure element made by {@link Document#group}: elements made until it is closed go
 * inside it. Close it, or use it in a try-with-resources statement.
 */
public final class StructureGroup implements AutoCloseable {

    private final Deque<Structure.Element> stack;
    private final Structure.Element element;
    private boolean open = true;

    StructureGroup(Deque<Structure.Element> stack, Structure.Element element) {
        this.stack = stack;
        this.element = element;
    }

    /** @throws IllegalStateException if a group opened inside this one is still open */
    @Override
    public void close() {
        if (!open) {
            return;
        }
        if (stack.peek() != element) {
            throw new IllegalStateException("close the groups opened inside this one first");
        }
        stack.pop();
        open = false;
    }
}
