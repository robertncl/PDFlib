"""Exceptions raised by pdflib."""

from __future__ import annotations

__all__ = ["PdfError", "PdfSyntaxError", "PdfUnsupportedError"]


class PdfError(Exception):
    """Base class of every error pdflib raises about a PDF file."""


class PdfSyntaxError(PdfError):
    """The file does not follow PDF syntax and could not be repaired.

    ``offset`` is the byte position where the problem was found, if known.
    """

    def __init__(self, message: str, offset: int | None = None) -> None:
        if offset is not None:
            message = f"{message} (at byte {offset})"
        super().__init__(message)
        self.offset = offset


class PdfUnsupportedError(PdfError):
    """The file uses a feature this version of pdflib does not support yet."""


class PdfPasswordError(PdfError):
    """The document is encrypted and the password given does not open it."""


class PdfPermissionError(PdfError):
    """The document was opened with its user password, and its permissions
    (7.6.3.2, Table 22) do not allow the change. The owner password allows any."""
