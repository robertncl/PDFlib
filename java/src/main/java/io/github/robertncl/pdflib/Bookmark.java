package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * An entry in the document outline, the bookmarks a viewer shows beside the pages (ISO 32000-1,
 * 12.3.3). Make one with {@link Document#addBookmark} and add entries under it with {@link #add}.
 */
public final class Bookmark {

    private final Document document;
    private final String title;
    private final Page page;
    private final Double top;
    private final boolean open;
    private final List<Bookmark> children = new ArrayList<>();

    Bookmark(Document document, String title, Page page, Double top, boolean open) {
        document.checkPage(page);
        this.document = document;
        this.title = Objects.requireNonNull(title, "title");
        this.page = page;
        this.top = Document.checkTop(top);
        this.open = open;
    }

    public Bookmark add(String title, Page page) {
        return add(title, page, null, true);
    }

    /**
     * Adds an entry under this one, opening {@code page} (with {@code top}, at that height).
     *
     * @param open whether the entries under the new one show at first
     */
    public Bookmark add(String title, Page page, Double top, boolean open) {
        Bookmark child = new Bookmark(document, title, page, top, open);
        children.add(child);
        return child;
    }

    public String getTitle() {
        return title;
    }

    public Page getPage() {
        return page;
    }

    /** The height at the top of the view on the page, or null to show the whole page. */
    public Double getTop() {
        return top;
    }

    public boolean isOpen() {
        return open;
    }

    public List<Bookmark> getChildren() {
        return Collections.unmodifiableList(children);
    }
}
