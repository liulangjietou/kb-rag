"""PPTX parser using stdlib zipfile + defusedxml (zero extra dependencies).

Extracts slide titles, body paragraphs, tables (as Markdown tables), speaker
notes, and embedded slide images in slide order, with full zip-bomb and XXE
protection via app.security.

Author: owlzhangfq@gmail.com
"""

import io
import logging
import posixpath
import re
import zipfile
from typing import Dict, List, Set, Tuple

import defusedxml.ElementTree as ET

from app.errors import ErrorCode, ParseError
from app.models import PageContent, ParseData
from app.parsers.base import BaseParser
from app.parsers.images import KIND_EMBEDDED, ImageAssetCollector, guess_media_type, image_placeholder
from app.security import ensure_zip_is_safe

logger = logging.getLogger(__name__)

_NS_A = "http://schemas.openxmlformats.org/drawingml/2006/main"
_NS_R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
_NS_REL = "http://schemas.openxmlformats.org/package/2006/relationships"
_SLIDE_PATTERN = re.compile(r"^ppt/slides/slide(\d+)\.xml$")


def _local_name(tag: str) -> str:
    return tag.rsplit("}", 1)[-1] if "}" in tag else tag


def _extract_paragraphs(node) -> List[str]:
    lines: List[str] = []
    for elem in node.iter(f"{{{_NS_A}}}p"):
        texts = [t.text for t in elem.iter(f"{{{_NS_A}}}t") if t.text]
        joined = "".join(texts).strip()
        if joined:
            lines.append(joined)
    return lines


def _extract_table_markdown(tbl_elem) -> str:
    rows: List[List[str]] = []
    for tr in tbl_elem.findall(f"{{{_NS_A}}}tr"):
        cells: List[str] = []
        for tc in tr.findall(f"{{{_NS_A}}}tc"):
            cell_text = " ".join(_extract_paragraphs(tc)).replace("|", "\\|").strip()
            cells.append(cell_text)
        if any(cells):
            rows.append(cells)
    if not rows:
        return ""
    col_count = max(len(r) for r in rows)
    normalized = [r + [""] * (col_count - len(r)) for r in rows]
    header = "| " + " | ".join(normalized[0]) + " |"
    sep = "| " + " | ".join("---" for _ in range(col_count)) + " |"
    body = ["| " + " | ".join(r) + " |" for r in normalized[1:]]
    return "\n".join([header, sep] + body)


def _load_rels(zf: zipfile.ZipFile, slide_path: str) -> Dict[str, str]:
    base_dir, file_name = posixpath.split(slide_path)
    rels_path = posixpath.join(base_dir, "_rels", f"{file_name}.rels")
    if rels_path not in zf.namelist():
        return {}
    rels: Dict[str, str] = {}
    try:
        root = ET.fromstring(zf.read(rels_path))
        for rel in root.findall(f"{{{_NS_REL}}}Relationship"):
            rid = rel.attrib.get("Id")
            target = rel.attrib.get("Target")
            if rid and target and not target.startswith(("http://", "https://", "mailto:")):
                resolved = posixpath.normpath(posixpath.join(base_dir, target))
                rels[rid] = resolved
    except Exception:
        return {}
    return rels


class PptxParser(BaseParser):
    """Parses OOXML PowerPoint (.pptx) presentations into per-slide Markdown."""

    def parse(self, content: bytes, filename: str) -> ParseData:
        ensure_zip_is_safe(content)
        try:
            zf = zipfile.ZipFile(io.BytesIO(content))
        except Exception as exc:
            logger.error("pptx parse failed, errorCode=%s, filename=%s, stage=open",
                         ErrorCode.PARSE_FAILED, filename)
            raise ParseError(f"failed to open pptx: {exc}") from exc

        try:
            with zf:
                slide_entries: List[Tuple[int, str]] = []
                for name in zf.namelist():
                    m = _SLIDE_PATTERN.match(name)
                    if m:
                        slide_entries.append((int(m.group(1)), name))
                slide_entries.sort(key=lambda item: item[0])

                collector = ImageAssetCollector()
                seen_media: Set[str] = set()
                pages: List[PageContent] = []
                markdown_parts: List[str] = []

                for slide_no, slide_path in slide_entries:
                    slide_root = ET.fromstring(zf.read(slide_path))
                    rels = _load_rels(zf, slide_path)
                    blocks: List[str] = []

                    for elem in slide_root.iter():
                        local = _local_name(elem.tag)
                        if local == "sp":
                            paras = _extract_paragraphs(elem)
                            if paras:
                                blocks.append("\n".join(paras))
                        elif local == "tbl":
                            md_table = _extract_table_markdown(elem)
                            if md_table:
                                blocks.append(md_table)
                        elif local == "blip":
                            rid = elem.attrib.get(f"{{{_NS_R}}}embed")
                            media_path = rels.get(rid or "")
                            if media_path and media_path not in seen_media and media_path in zf.namelist():
                                seen_media.add(media_path)
                                ext = posixpath.splitext(media_path)[1].lstrip(".").lower()
                                media_type = guess_media_type(ext)
                                img_id = collector.try_add(
                                    slide_no, kind=KIND_EMBEDDED,
                                    media_type=media_type, raw_bytes=zf.read(media_path),
                                )
                                if img_id:
                                    blocks.append(image_placeholder(img_id))

                    # 提取演讲者备注（如存在）
                    notes_path = f"ppt/notesSlides/notesSlide{slide_no}.xml"
                    if notes_path in zf.namelist():
                        try:
                            notes_root = ET.fromstring(zf.read(notes_path))
                            notes_lines = _extract_paragraphs(notes_root)
                            if notes_lines:
                                blocks.append("备注：" + "\n".join(notes_lines))
                        except Exception:
                            pass

                    slide_text = "\n\n".join(blocks).strip()
                    page_markdown = f"## Slide {slide_no}\n\n{slide_text}" if slide_text else f"## Slide {slide_no}"
                    markdown_parts.append(page_markdown)
                    pages.append(
                        PageContent(
                            page_no=slide_no,
                            text=slide_text,
                            markdown=page_markdown,
                            scanned=False,
                            ocr_source=None,
                        )
                    )

                return ParseData(
                    markdown="\n\n".join(markdown_parts),
                    pages=pages,
                    images=collector.images,
                    warnings=collector.warnings,
                )
        except ParseError:
            raise
        except Exception as exc:
            logger.error("pptx parse failed, errorCode=%s, filename=%s, stage=extract",
                         ErrorCode.PARSE_FAILED, filename)
            raise ParseError(f"failed to extract pptx content: {exc}") from exc
