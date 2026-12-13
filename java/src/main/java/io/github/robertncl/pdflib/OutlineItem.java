package io.github.robertncl.pdflib;

import java.util.List;

/**
 * An outline item (a bookmark) read from a document (ISO 32000-1, 12.3.3).
 *
 * @param title the title
 * @param page the page it opens, a zero-based index, or null when it opens no page of this document
 * @param top the top of the view on that page in points, when the destination gives one
 * @param open whether its children show
 * @param children the items under it
 */
public record OutlineItem(String title, Integer page, Double top, boolean open, List<OutlineItem> children) {

    public OutlineItem {
        children = List.copyOf(children);
    }
}
