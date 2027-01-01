package io.github.robertncl.pdflib;

import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Files are the same whatever the default locale is: {@code String.format} writes numbers in the digits of some
 * languages, and case depends on the language too.
 */
class LocaleTest {

    private final Locale before = Locale.getDefault();

    @AfterEach
    void restore() {
        Locale.setDefault(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ar-EG", "fa-IR", "ne-NP", "my-MM", "tr-TR"})
    void sameFilesInEveryLocale(String tag) throws Exception {
        Locale.setDefault(Locale.forLanguageTag(tag));
        new EditorTest().editsAreIdenticalAcrossLanguages();
        new PdfuaTest().identicalAcrossLanguages();
        SignatureTest signatures = new SignatureTest();
        signatures.identicalAcrossLanguages();
        signatures.signAndVerify();
        signatures.pdfDates();
    }
}
