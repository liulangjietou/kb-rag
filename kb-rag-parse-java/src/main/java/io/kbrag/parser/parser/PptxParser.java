package io.kbrag.parser.parser;

import io.kbrag.parser.config.ParserProperties;
import io.kbrag.parser.error.ErrorCode;
import io.kbrag.parser.error.ParseException;
import io.kbrag.parser.model.PageContent;
import io.kbrag.parser.model.ParseData;
import io.kbrag.parser.security.ZipSafetyGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFNotes;
import org.apache.poi.xslf.usermodel.XSLFPictureData;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTable;
import org.apache.poi.xslf.usermodel.XSLFTableCell;
import org.apache.poi.xslf.usermodel.XSLFTableRow;
import org.apache.poi.xslf.usermodel.XSLFTextParagraph;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * PPTX parser backed by Apache POI XSLF; extracts per-slide text, Markdown tables, speaker notes
 * and embedded images, with zip-bomb precheck via {@link ZipSafetyGuard}.
 *
 * @author owlzhangfq@gmail.com
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PptxParser implements DocumentParser {

    private final ParserProperties properties;

    @Override
    public ParseData parse(byte[] content, String filename) {
        ZipSafetyGuard.ensureZipIsSafe(content);
        try (XMLSlideShow show = new XMLSlideShow(new ByteArrayInputStream(content))) {
            ImageAssetCollector collector = new ImageAssetCollector(properties);
            Set<String> seenMedia = new HashSet<>();
            List<PageContent> pages = new ArrayList<>();
            List<String> markdownParts = new ArrayList<>();

            int slideNo = 0;
            for (XSLFSlide slide : show.getSlides()) {
                slideNo++;
                List<String> blocks = new ArrayList<>();
                for (XSLFShape shape : slide.getShapes()) {
                    if (shape instanceof XSLFTextShape textShape) {
                        String text = extractTextShape(textShape);
                        if (!text.isEmpty()) {
                            blocks.add(text);
                        }
                    } else if (shape instanceof XSLFTable table) {
                        String md = extractTable(table);
                        if (!md.isEmpty()) {
                            blocks.add(md);
                        }
                    } else if (shape instanceof XSLFPictureShape pic) {
                        XSLFPictureData data = pic.getPictureData();
                        if (data != null) {
                            String key = data.getPackagePart().getPartName().getName();
                            if (seenMedia.add(key)) {
                                String mediaType = MediaTypes.guess(data.suggestFileExtension());
                                String imageId = collector.tryAdd(slideNo, ImageKind.EMBEDDED,
                                        mediaType, data.getData());
                                if (imageId != null) {
                                    blocks.add(ImageAssetCollector.placeholder(imageId));
                                }
                            }
                        }
                    }
                }
                XSLFNotes notes = slide.getNotes();
                if (notes != null) {
                    List<String> noteLines = new ArrayList<>();
                    for (XSLFShape shape : notes.getShapes()) {
                        if (shape instanceof XSLFTextShape noteShape) {
                            String noteText = extractTextShape(noteShape);
                            if (!noteText.isEmpty()) {
                                noteLines.add(noteText);
                            }
                        }
                    }
                    if (!noteLines.isEmpty()) {
                        blocks.add("备注：" + String.join("\n", noteLines));
                    }
                }
                String slideText = String.join("\n\n", blocks).trim();
                String pageMarkdown = slideText.isEmpty()
                        ? "## Slide " + slideNo
                        : "## Slide " + slideNo + "\n\n" + slideText;
                markdownParts.add(pageMarkdown);
                pages.add(new PageContent(slideNo, slideText, pageMarkdown, false, null));
            }
            return new ParseData(String.join("\n\n", markdownParts), pages,
                    collector.getImages(), collector.getWarnings());
        } catch (ParseException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            log.error("pptx parse failed, errorCode={}, filename={}", ErrorCode.PARSE_FAILED, filename, e);
            throw new ParseException("failed to parse pptx: " + e.getMessage(), e);
        }
    }

    private String extractTextShape(XSLFTextShape shape) {
        List<String> lines = new ArrayList<>();
        for (XSLFTextParagraph p : shape.getTextParagraphs()) {
            String text = p.getText();
            if (text != null && !text.isBlank()) {
                lines.add(text.trim());
            }
        }
        return String.join("\n", lines);
    }

    private String extractTable(XSLFTable table) {
        List<List<String>> rows = new ArrayList<>();
        for (XSLFTableRow row : table.getRows()) {
            List<String> cells = new ArrayList<>();
            boolean anyNonEmpty = false;
            for (XSLFTableCell cell : row.getCells()) {
                String text = cell.getText() == null ? "" : cell.getText().replace("\n", " ").replace("|", "\\|").trim();
                if (!text.isEmpty()) {
                    anyNonEmpty = true;
                }
                cells.add(text);
            }
            if (anyNonEmpty) {
                rows.add(cells);
            }
        }
        return TableMarkdown.render(rows);
    }
}
