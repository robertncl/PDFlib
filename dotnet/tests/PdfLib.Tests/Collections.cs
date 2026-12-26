namespace PdfLib.Tests;

// Tests in these collections change static state of the library that every other test reads: the source of random bytes
// and the limits on page content. So no other test runs while they do.

[CollectionDefinition("RandomBytes", DisableParallelization = true)]
public class RandomBytesCollection
{
}

[CollectionDefinition("TextExtractor", DisableParallelization = true)]
public class TextExtractorCollection
{
}
