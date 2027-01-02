"""An MIT-licensed PDF library written from the PDF specification (ISO 32000)."""

from .actions import Action, ActionInfo
from .annotations import Annotation
from .barcodes import Barcode, Code128, LinearBarcode, QRCode
from .data_matrix import DataMatrix
from .linear_barcodes import EAN8, EAN13, ITF, MSI, UPCA, UPCE, Codabar, Code39
from .form_data import FormData
from .forms import FieldWidget, FormField
from .signatures import (
    CertificateInfo, Certification, FieldLock, SignatureInfo, Signer, TimestampAuthority, TimestampInfo,
)
from .structure import MarkedContent, StructureGroup
from .tables import Cell, Table, TableResult
from .assembler import Assembler, merge, split
from .changes import ChangeKind, DocumentChange
from .colors import IccProfile, LabColors, SpaceColor, SpotColor
from .content import ContentBuilder
from .graphics import GraphicsScope, LinearGradient, Pattern, RadialGradient, Shape, TilingPattern
from .document import Bookmark, Document, DocumentInfo, Page, PageSize
from .editor import EditPage, Editor
from .errors import PdfError, PdfPasswordError, PdfPermissionError, PdfSyntaxError, PdfUnsupportedError
from .filters import decode as decode_filters
from .images import Image, ImageFormatError
from .fonts import STANDARD_FONTS, StandardFont, standard_font
from .truetype import FontFormatError, TrueTypeFont
from .trust import Revocation, TrustInfo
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
from .outline import OutlineItem
from .navigation import Attachment, ViewerPreferences
from .validation import ValidationData
from .recipients import CertificateKey
from .svg import Svg
from .structure_reader import StructureContent, StructureElement, StructureObject
from .layers import Layer, LayerInfo, LayerScope
from .pdf417 import PDF417
from .postal_barcodes import PLANET, POSTNET
from .page_images import PageImage
from .parser import Parser
from .reader import PdfReader
from .security import Permission
from .text import TextChunk
from .writer import SUPPORTED_VERSIONS, PdfWriter

__version__ = "0.1.0"

__all__ = [
    "StructureContent",
    "StructureElement",
    "StructureObject",
    "Svg",
    "Attachment",
    "Barcode",
    "Codabar",
    "DataMatrix",
    "Code128",
    "Code39",
    "EAN13",
    "EAN8",
    "ITF",
    "LinearBarcode",
    "MSI",
    "PDF417",
    "PLANET",
    "POSTNET",
    "QRCode",
    "UPCA",
    "UPCE",
    "Layer",
    "LayerInfo",
    "LayerScope",
    "ViewerPreferences",
    "PdfPasswordError",
    "PdfPermissionError",
    "Permission",
    "Action",
    "ActionInfo",
    "Annotation",
    "Assembler",
    "merge",
    "split",
    "Image",
    "ImageFormatError",
    "IccProfile",
    "LabColors",
    "SpaceColor",
    "SpotColor",
    "ContentBuilder",
    "GraphicsScope",
    "LinearGradient",
    "Pattern",
    "RadialGradient",
    "Shape",
    "TilingPattern",
    "Bookmark",
    "Document",
    "EditPage",
    "Editor",
    "Cell",
    "CertificateInfo",
    "Certification",
    "TimestampAuthority",
    "TimestampInfo",
    "Revocation",
    "TrustInfo",
    "ValidationData",
    "CertificateKey",
    "FieldWidget",
    "FormData",
    "FormField",
    "SignatureInfo",
    "MarkedContent",
    "Signer",
    "StructureGroup",
    "Table",
    "TableResult",
    "ChangeKind",
    "DocumentChange",
    "DocumentInfo",
    "Page",
    "PageSize",
    "STANDARD_FONTS",
    "StandardFont",
    "TrueTypeFont",
    "FieldLock",
    "FontFormatError",
    "standard_font",
    "FALSE",
    "NULL",
    "TRUE",
    "OutlineItem",
    "PageImage",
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
    "TextChunk",
    "decode_filters",
    "format_real",
    "to_pdf",
]
