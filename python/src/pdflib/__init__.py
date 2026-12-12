"""An MIT-licensed PDF library written from the PDF specification (ISO 32000)."""

from .errors import PdfError, PdfSyntaxError, PdfUnsupportedError
from .filters import decode as decode_filters
from .objects import (
    FALSE,
    NULL,
    TRUE,
    PdfArray,
    PdfBoolean,
    PdfDictionary,
    PdfInteger,
    PdfName,
    PdfNull,
    PdfObject,
    PdfReal,
    PdfReference,
    PdfStream,
    PdfString,
    format_real,
    to_pdf,
)
from .parser import Parser
from .reader import PdfReader
from .writer import SUPPORTED_VERSIONS, PdfWriter

__version__ = "0.1.0"

__all__ = [
    "FALSE",
    "NULL",
    "TRUE",
    "PdfArray",
    "PdfBoolean",
    "PdfDictionary",
    "PdfError",
    "PdfInteger",
    "PdfName",
    "PdfNull",
    "PdfObject",
    "PdfReader",
    "PdfReal",
    "PdfReference",
    "PdfStream",
    "PdfString",
    "PdfSyntaxError",
    "PdfUnsupportedError",
    "PdfWriter",
    "Parser",
    "SUPPORTED_VERSIONS",
    "decode_filters",
    "format_real",
    "to_pdf",
]
