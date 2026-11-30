package io.kbrag.app.chat;

import io.kbrag.common.api.ErrorCode;
import io.kbrag.common.exception.BizException;
import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.Image;
import org.commonmark.node.Link;
import org.commonmark.node.Text;
import org.commonmark.parser.Parser;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 校验生成内容的引用契约；不改写答案，也不推断某段证据是否支持结论。 */
final class AnswerCitationValidator {
    private static final Parser MARKDOWN = Parser.builder().build();
    private static final Pattern CITATION = Pattern.compile("\\[([0-9]+)\\]");
    /** 识别中文公文文号年份（如 财税[2025]12号、国发[2024]3号），避免将正文中正常公文编号误杀为越界引用。 */
    private static final Pattern OFFICIAL_DOC_YEAR = Pattern.compile("[\\u4e00-\\u9fa5]\\[(?:19|20)[0-9]{2}\\]");
    private static final int MAX_INDEX_DIGITS = 9;

    private AnswerCitationValidator() { }

    /** 仅检查 Markdown 正文；代码、链接、图片及公文年份文号不是本轮引用控件。 */
    static void validate(String answer, int referenceCount) {
        if (answer == null || answer.isEmpty()) return;
        MARKDOWN.parse(answer).accept(new AbstractVisitor() {
            @Override
            public void visit(Text text) {
                String literal = text.getLiteral();
                Matcher matcher = CITATION.matcher(literal);
                while (matcher.find()) {
                    if (isOfficialDocYear(literal, matcher.start(), matcher.end())) {
                        continue;
                    }
                    String digits = matcher.group(1);
                    if (digits.length() > MAX_INDEX_DIGITS) throw invalidCitation();
                    int index = Integer.parseInt(digits);
                    if (index < 1 || index > referenceCount) throw invalidCitation();
                }
            }

            @Override
            public void visit(Link link) { /* 普通 Markdown 链接不转换为本轮引用。 */ }

            @Override
            public void visit(Image image) { /* 图片替代文本不属于回答引用。 */ }
        });
    }

    private static boolean isOfficialDocYear(String literal, int start, int end) {
        if (start <= 0) {
            return false;
        }
        return OFFICIAL_DOC_YEAR.matcher(literal.substring(start - 1, end)).matches();
    }

    private static BizException invalidCitation() {
        return new BizException(ErrorCode.ANSWER_CITATION_INVALID,
                "回答引用校验未通过，当前内容仅供核查，请重新生成");
    }
}
