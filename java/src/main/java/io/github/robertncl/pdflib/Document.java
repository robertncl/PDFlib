package io.github.robertncl.pdflib;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A new PDF document built from pages; {@link #save(Path)} or {@link #toBytes()} writes it.
 *
 * <pre>{@code
 * Document doc = new Document();
 * doc.getInfo().setTitle("Hello");
 * Page page = doc.addPage(PageSize.A4);
 * page.drawText("Hello, world", 72, 770, "Helvetica-Bold", 24);
 * doc.save(Path.of("hello.pdf"));
 * }</pre>
 */
public final class Document {

    private Object[] encryption; // user password, owner password, permissions

    private final String version;
    private final DocumentInfo info = new DocumentInfo();
    private final List<Page> pages = new ArrayList<>();
    private final Map<String, String> fonts = new LinkedHashMap<>(); // font name -> resource name
    private final Map<Image, String> images = new java.util.IdentityHashMap<>(); // image -> resource name
    private final List<Image> imageOrder = new ArrayList<>();

    public Document() {
        this("1.7");
    }

    public Document(String version) {
        new PdfWriter(version); // validates the version
        this.version = version;
    }

    public DocumentInfo getInfo() {
        return info;
    }

    public List<Page> getPages() {
        return Collections.unmodifiableList(pages);
    }

    public Page addPage() {
        return addPage(PageSize.A4);
    }

    public Page addPage(PageSize size) {
        return addPage(size.width(), size.height());
    }

    public Page addPage(double width, double height) {
        Page page = new Page(this, width, height);
        pages.add(page);
        return page;
    }

    String fontResource(StandardFont font) {
        return fonts.computeIfAbsent(font.getName(), n -> "F" + (fonts.size() + 1));
    }

    String imageResource(Image image) {
        String resource = images.get(image);
        if (resource == null) {
            resource = "Im" + (images.size() + 1);
            images.put(image, resource);
            imageOrder.add(image);
        }
        return resource;
    }

    /**
     * Lays out the objects. The order is fixed so every language writes the same bytes:
     * page tree root, fonts, images (each soft mask before its image), then per page its content
     * and page dictionary, then catalog and info.
     */
    /**
     * Encrypts the file when it is written, with AES-256; see
     * {@link PdfWriter#encrypt(String, String, int)}. New keys are made each time it is written.
     */
    public void encrypt(String userPassword, String ownerPassword, int permissions) {
        encryption = new Object[] {userPassword == null ? "" : userPassword, ownerPassword, permissions};
    }

    public byte[] toBytes() {
        if (pages.isEmpty()) {
            throw new IllegalStateException("a document needs at least one page");
        }
        PdfWriter writer = new PdfWriter(version);
        PdfReference pagesRef = writer.reserve();
        Map<String, PdfReference> fontRefs = new LinkedHashMap<>();
        for (String name : fonts.keySet()) {
            fontRefs.put(name, writer.add(StandardFont.of(name).toDictionary()));
        }
        Map<Image, PdfReference> imageRefs = new java.util.IdentityHashMap<>();
        for (Image image : imageOrder) {
            PdfStream xobject = image.getXObject();
            if (image.getSMask() != null) {
                xobject = new PdfStream(xobject.getData(), new PdfDictionary(xobject.getDictionary().entries()));
                xobject.getDictionary().put("SMask", writer.add(image.getSMask()));
            }
            imageRefs.put(image, writer.add(xobject));
        }
        PdfArray kids = new PdfArray();
        for (Page page : pages) {
            PdfReference content = writer.add(new PdfStream(page.getContent().getData()));
            PdfDictionary resources = new PdfDictionary();
            if (!page.getFonts().isEmpty()) {
                PdfDictionary fontDict = new PdfDictionary();
                page.getFonts().forEach((resource, name) -> fontDict.put(resource, fontRefs.get(name)));
                resources.put("Font", fontDict);
            }
            if (!page.getImages().isEmpty()) {
                PdfDictionary xobjects = new PdfDictionary();
                page.getImages().forEach((resource, image) -> xobjects.put(resource, imageRefs.get(image)));
                resources.put("XObject", xobjects);
            }
            kids.add(writer.add(new PdfDictionary()
                    .put("Type", new PdfName("Page"))
                    .put("Parent", pagesRef)
                    .put("MediaBox", PdfArray.of(0, 0, page.getWidth(), page.getHeight()))
                    .put("Resources", resources)
                    .put("Contents", content)));
        }
        writer.set(pagesRef, new PdfDictionary()
                .put("Type", new PdfName("Pages")).put("Kids", kids).put("Count", kids.size()));
        PdfReference root = writer.add(new PdfDictionary().put("Type", new PdfName("Catalog")).put("Pages", pagesRef));
        PdfDictionary infoDict = info.toDictionary();
        PdfReference infoRef = infoDict == null ? null : writer.add(infoDict);
        if (encryption != null) {
            writer.encrypt((String) encryption[0], (String) encryption[1], (Integer) encryption[2]);
        }
        return writer.toBytes(root, infoRef);
    }

    public void save(Path path) throws IOException {
        Files.write(path, toBytes());
    }
}
