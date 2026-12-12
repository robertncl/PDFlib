package io.github.robertncl.pdflib;

/** The document information dictionary (14.3.3). Empty fields are left out. */
public final class DocumentInfo {

    private String title;
    private String author;
    private String subject;
    private String keywords;
    private String creator;
    private String producer;

    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getAuthor() { return author; }
    public void setAuthor(String author) { this.author = author; }
    public String getSubject() { return subject; }
    public void setSubject(String subject) { this.subject = subject; }
    public String getKeywords() { return keywords; }
    public void setKeywords(String keywords) { this.keywords = keywords; }
    public String getCreator() { return creator; }
    public void setCreator(String creator) { this.creator = creator; }
    public String getProducer() { return producer; }
    public void setProducer(String producer) { this.producer = producer; }

    /** The dictionary to write, or null when every field is empty. */
    public PdfDictionary toDictionary() {
        PdfDictionary d = new PdfDictionary();
        String[][] fields = {
            {"Title", title}, {"Author", author}, {"Subject", subject},
            {"Keywords", keywords}, {"Creator", creator}, {"Producer", producer},
        };
        for (String[] field : fields) {
            if (field[1] != null && !field[1].isEmpty()) {
                d.put(field[0], PdfString.text(field[1]));
            }
        }
        return d.size() > 0 ? d : null;
    }
}
