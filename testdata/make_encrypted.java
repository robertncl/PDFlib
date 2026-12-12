// Writes the encrypted test files with Apache PDFBox, an independent
// implementation of the standard security handler. Run from this directory:
//   java -cp pdfbox-3.0.4.jar:pdfbox-io-3.0.4.jar:fontbox-3.0.4.jar:commons-logging-1.2.jar make_encrypted.java
// PDFBox picks random keys and IDs, so each run gives different bytes.
import java.io.File;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

public class make_encrypted {
    static void write(String name, String user, int keyLength, boolean aes) throws Exception {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                cs.newLineAtOffset(72, 700);
                cs.showText("Secret text");
                cs.endText();
            }
            doc.getDocumentInformation().setTitle("Secret title");
            AccessPermission permissions = new AccessPermission();
            permissions.setCanExtractContent(false); // copying text not allowed
            StandardProtectionPolicy policy = new StandardProtectionPolicy("owner", user, permissions);
            policy.setEncryptionKeyLength(keyLength);
            policy.setPreferAES(aes);
            doc.protect(policy);
            doc.save(new File(name));
        }
    }

    public static void main(String[] args) throws Exception {
        write("rc4-40.pdf", "user", 40, false);
        write("rc4-128.pdf", "user", 128, false);
        write("aes-128.pdf", "user", 128, true);
        write("aes-256.pdf", "user", 256, true);
        write("aes-256-no-user-password.pdf", "", 256, true);
    }
}
