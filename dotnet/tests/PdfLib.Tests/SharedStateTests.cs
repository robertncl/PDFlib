namespace PdfLib.Tests;

// Classes of tests run at the same time, but not those of a collection that is defined here: each of them runs alone,
// after the others. Tests that change static state of the library belong in one, so that no other test sees the change.

/// <summary>Tests that replace <c>SecurityHandler.RandomBytes</c>, which every test that encrypts or signs uses.</summary>
[CollectionDefinition("RandomBytes", DisableParallelization = true)]
public class RandomBytesTests
{
}

/// <summary>Tests that lower the limits of <c>TextExtractor</c>, which every test that reads text is held to.</summary>
[CollectionDefinition("TextExtractor", DisableParallelization = true)]
public class TextExtractorLimitsTests
{
}
