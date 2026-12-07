#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
确定性生成云帆智联企业场景评测语料（docx / xlsx / pdf，含内嵌 PNG 架构与流程图）。

所有文档均为本项目原创企业模拟语料，不含任何真实企业、个人隐私或第三方版权内容。
脚本通过固定 OOXML zip 时间戳与 ReportLab invariant=1 保证重复生成字节级一致，
从而让 manifest.json 与 datasets/*.json 中的 content_hash_sha256 长期稳定可复现。

用法：
    python3 generate_enterprise_docs.py
"""

from __future__ import annotations

import datetime
import hashlib
import os
import re
import tempfile
import zipfile
from pathlib import Path
from typing import Callable, Dict, List, Optional, Tuple

from docx import Document
from docx.shared import Pt
from openpyxl import Workbook
from openpyxl.styles import Alignment, Font, PatternFill
from openpyxl.utils import get_column_letter
from PIL import Image as PILImage
from PIL import ImageDraw, ImageFont
from reportlab.lib.pagesizes import A4
from reportlab.lib.styles import ParagraphStyle
from reportlab.lib.units import cm
from reportlab.pdfbase import pdfmetrics
from reportlab.pdfbase.cidfonts import UnicodeCIDFont
from reportlab.platypus import Image as RLImage
from reportlab.platypus import Paragraph, SimpleDocTemplate, Spacer

SUITE_DIR = Path(__file__).resolve().parent.parent
DOCS_DIR = SUITE_DIR / "docs"

FIXED_TIMESTAMP = datetime.datetime(2026, 8, 1, 0, 0, 0)
ZIP_FIXED_DATE_TIME = (2026, 8, 1, 0, 0, 0)
DOC_AUTHOR = "kb-rag eval-suites enterprise-v1"

CJK_FONT_CANDIDATES = [
    "/System/Library/Fonts/STHeiti Medium.ttc",
    "/System/Library/Fonts/Supplemental/Songti.ttc",
    "/usr/share/fonts/truetype/noto/NotoSansCJKsc-Regular.otf",
    "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
    "/usr/share/fonts/truetype/wqy/wqy-microhei.ttc",
    "C:\\Windows\\Fonts\\msyh.ttc",
]


def _find_cjk_font() -> Optional[str]:
    for path in CJK_FONT_CANDIDATES:
        if os.path.isfile(path):
            return path
    return None


def _load_font(font_path: Optional[str], size: int) -> ImageFont.ImageFont:
    if font_path:
        try:
            return ImageFont.truetype(font_path, size)
        except OSError:
            pass
    return ImageFont.load_default()


def _normalize_zip_timestamps(
    path: Path, content_patch: Optional[Dict[str, Callable[[bytes], bytes]]] = None
) -> None:
    """统一改写 OOXML 容器内部每个 zip 条目的时间戳，消除重复生成时的哈希漂移。"""
    content_patch = content_patch or {}
    with zipfile.ZipFile(path, "r") as src:
        entries = [(info, src.read(info.filename)) for info in src.infolist()]

    tmp_path = Path(str(path) + ".tmp")
    with zipfile.ZipFile(tmp_path, "w", zipfile.ZIP_DEFLATED) as dst:
        for info, data in entries:
            if info.filename in content_patch:
                data = content_patch[info.filename](data)
            new_info = zipfile.ZipInfo(info.filename, date_time=ZIP_FIXED_DATE_TIME)
            new_info.compress_type = zipfile.ZIP_DEFLATED
            new_info.external_attr = info.external_attr
            dst.writestr(new_info, data)
    os.replace(tmp_path, path)


def _patch_core_xml_timestamps(data: bytes) -> bytes:
    """将 openpyxl/python-docx 写入的 dcterms:created/modified 统一锁定到固定时间。"""
    iso = FIXED_TIMESTAMP.strftime("%Y-%m-%dT%H:%M:%SZ")
    text = data.decode("utf-8")
    text = re.sub(
        r"(<dcterms:(?:created|modified)[^>]*>)[^<]*(</dcterms:(?:created|modified)>)",
        rf"\g<1>{iso}\g<2>",
        text,
    )
    return text.encode("utf-8")


def _configure_docx_doc() -> Document:
    doc = Document()
    doc.core_properties.author = DOC_AUTHOR
    doc.core_properties.created = FIXED_TIMESTAMP
    doc.core_properties.modified = FIXED_TIMESTAMP
    style = doc.styles["Normal"]
    style.font.name = "PingFang SC"
    style.font.size = Pt(11)
    return doc


def _build_hr_travel_docx() -> Path:
    """生成 hr-02-travel-and-reimbursement.docx（差旅与费用报销管理规范）。"""
    out_path = DOCS_DIR / "hr-02-travel-and-reimbursement.docx"
    doc = _configure_docx_doc()

    doc.add_heading("云帆智联差旅与费用报销管理规范（2026 版）", level=1)
    doc.add_paragraph(
        "生效日期：2026 年 1 月 1 日｜归口部门：财务管理部｜"
        "适用范围：云帆智联科技有限公司全体因公出差及发生业务费用的员工。"
    )

    doc.add_heading("一、差旅城市分级与事前审批", level=2)
    doc.add_heading("1.1 城市分级目录", level=3)
    doc.add_paragraph(
        "公司差旅费用标准按目的地城市消费水平划分为三类：一线城市包括北京、上海、广州、深圳四座城市；"
        "新一线与省会城市包括杭州、成都、南京、武汉、西安、苏州、重庆、天津、青岛、长沙、厦门及各省会城市；"
        "其余地级市、县级市及乡镇统一归为其他城市。港澳台及海外出差须另行提交跨国差旅专项审批单。"
    )
    doc.add_heading("1.2 差旅事前申请规则", level=3)
    doc.add_paragraph(
        "所有因公出差均须在出发前至少 1 个工作日在 OA 差旅模块提交事前申请，写明出差事由、起止日期、目的地及预算金额。"
        "未履行事前审批擅自出差的，财务部有权拒绝对该次行程的机票与住宿费予以报销；"
        "因紧急客户故障需要当日临时出发的，须在出发前获得直属主管即时通讯书面确认，并在抵达后 24 小时内补提 OA 出差单。"
    )

    doc.add_heading("二、交通、住宿与补贴标准", level=2)
    doc.add_heading("2.1 城际交通与市内交通", level=3)
    doc.add_paragraph(
        "城际交通遵循经济高效原则：P5 至 P7 级员工乘坐高铁二等座或飞机经济舱；"
        "P8 至 P9 级员工乘坐高铁一等座或飞机经济舱（单程飞行时长超过 4 小时可申请超级经济舱）；"
        "P10 及以上总监级员工可乘坐高铁商务座或飞机公务舱。单程高铁运行时间在 4 小时以内的线路，原则上优先选择高铁出行。"
    )
    doc.add_paragraph(
        "出差期间的市内交通实行定额与实报结合机制：机场或高铁站往返酒店及客户现场的打车费凭行程单实报实销，"
        "其余日常市内通勤每日上限为 120 元人民币，超额部分由个人自行承担。"
    )
    doc.add_heading("2.2 住宿标准与超标自付规则", level=3)
    doc.add_paragraph(
        "住宿费用须通过公司商旅平台预订并严格遵守职级与城市限额（详见《差旅与费用标准矩阵》Excel 表）。"
        "在大型展会期间或目的地酒店房源紧张导致基础房型高于标准上限的，员工可在出发前发起超标特批，"
        "上浮幅度不超过原标准 20% 且经部门总监审批通过后可全额报销；未经特批直接超标入住的，超出限额部分一律由员工自付。"
    )
    doc.add_paragraph(
        "连续出差跨越周末且下一周周一仍在同一城市继续执行任务的，若往返机票或高铁票总价高于周末两天住宿及餐补之和，"
        "经直属主管确认后可选择留驻当地并正常报销周末住宿费与差旅补贴。"
    )
    doc.add_heading("2.3 差旅餐补与业务招待互斥规则", level=3)
    doc.add_paragraph(
        "出差期间按自然日发放差旅餐补：一线城市每日 150 元，新一线与省会城市每日 120 元，其他城市每日 100 元，"
        "按出差单审批天数随报销款一并打入个人工资卡，无需另贴餐饮发票。"
        "若当日已报销客户业务招待餐费或参加公司统一提供餐饮的外部会议，则当日不再重复领取个人差旅餐补。"
    )

    doc.add_heading("三、报销时效、发票合规与特殊处理", level=2)
    doc.add_heading("3.1 报销提交时效与跨年截止日", level=3)
    doc.add_paragraph(
        "差旅费用报销单须在出差返回之日起 15 个自然日内提交至财务审核，逾期超过 30 个自然日未提交且无合理书面说明的，"
        "系统将自动冻结该笔出差单的报销入口，须经财务总监特批方可解锁。"
        "所有当年发生的费用票据须在次年 1 月 15 日 18:00 前完成线上提交与纸质单据寄送，逾期跨年发票财务一律不予受理。"
    )
    doc.add_heading("3.2 发票抬头、税号与大额附件要求", level=3)
    doc.add_paragraph(
        "员工报销须优先取得数电发票（电子增值税普通发票或专用发票），发票购买方抬头必须完整填写为“云帆智联科技有限公司”，"
        "纳税人识别号为 91310115MA9X8K2L00，抬头简写或税号缺失的发票将被退单。"
        "单笔报销金额超过 2000 元人民币的费用，除合规发票外，还须同时上传事前审批单截图及银行或第三方支付水单凭证。"
    )
    doc.add_heading("3.3 发票遗失与未成行退改签费用", level=3)
    doc.add_paragraph(
        "若不慎遗失纸质火车票或机票行程单，员工须向出票方或客运单位申请加盖财务专用章的记账联复印件或电子行程凭证，"
        "并附上本人签署的遗失情况说明，经部门总监签批后方可入账报销。"
        "因公司业务变动、客户改期或不可抗力导致的机票或火车票退改签手续费，凭行程取消通知与退票费发票据实报销；"
        "因员工个人原因误机或私自变更行程产生的额外退改签费用由个人承担。"
    )

    doc.save(out_path)
    _normalize_zip_timestamps(out_path, {"docProps/core.xml": _patch_core_xml_timestamps})
    return out_path


def _style_excel_sheet(ws, headers: List[str], rows: List[List[object]], col_widths: List[int]) -> None:
    header_fill = PatternFill(start_color="1F4E78", end_color="1F4E78", fill_type="solid")
    header_font = Font(name="PingFang SC", size=11, bold=True, color="FFFFFF")
    body_font = Font(name="PingFang SC", size=10)
    ws.append(headers)
    for col_idx in range(1, len(headers) + 1):
        cell = ws.cell(row=1, column=col_idx)
        cell.fill = header_fill
        cell.font = header_font
        cell.alignment = Alignment(horizontal="center", vertical="center", wrap_text=True)

    for row in rows:
        ws.append(row)
    for row_idx in range(2, len(rows) + 2):
        for col_idx in range(1, len(headers) + 1):
            cell = ws.cell(row=row_idx, column=col_idx)
            cell.font = body_font
            cell.alignment = Alignment(vertical="center", wrap_text=True)

    for idx, width in enumerate(col_widths, start=1):
        ws.column_dimensions[get_column_letter(idx)].width = width


def _build_hr_expense_xlsx() -> Path:
    """生成 hr-03-expense-matrix.xlsx（差旅与费用标准矩阵 + 福利与津贴目录）。"""
    out_path = DOCS_DIR / "hr-03-expense-matrix.xlsx"
    wb = Workbook()
    wb.properties.creator = DOC_AUTHOR
    wb.properties.created = FIXED_TIMESTAMP
    wb.properties.modified = FIXED_TIMESTAMP

    ws1 = wb.active
    ws1.title = "差旅与费用标准矩阵"
    _style_excel_sheet(
        ws1,
        headers=[
            "职级区间",
            "一线城市住宿上限(元/晚)",
            "新一线住宿上限(元/晚)",
            "其他城市住宿上限(元/晚)",
            "默认高铁与航班席别",
            "单次客户招待人均上限(元)",
            "执行口径说明",
        ],
        rows=[
            [
                "P5-P7（专员/工程师）",
                650,
                480,
                350,
                "高铁二等座 / 飞机经济舱",
                200,
                "P5至P7级员工一线城市住宿上限650元每晚，新一线480元每晚，其他城市350元每晚，客户招待须事前申请且人均不超过200元。",
            ],
            [
                "P8-P9（经理/高级专家）",
                850,
                620,
                450,
                "高铁一等座 / 飞机经济舱（超4小时可超经）",
                300,
                "P8至P9级员工一线城市住宿上限850元每晚，新一线620元每晚，其他城市450元每晚，单程飞行超4小时可申请超级经济舱。",
            ],
            [
                "P10+（总监及以上）",
                1200,
                900,
                650,
                "高铁商务座 / 飞机公务舱",
                500,
                "P10及以上总监级员工一线城市住宿上限1200元每晚，新一线900元每晚，其他城市650元每晚，重要商务招待人均上限500元。",
            ],
            [
                "实习生与外包驻场",
                450,
                350,
                260,
                "高铁二等座 / 飞机经济舱（不支持超标特批）",
                0,
                "实习生与外包人员因公出差须由项目负责人代为提交预算单，不享有客户业务招待额度，一线住宿上限固定450元每晚。",
            ],
        ],
        col_widths=[24, 20, 20, 20, 34, 22, 62],
    )

    ws2 = wb.create_sheet(title="福利与津贴目录")
    _style_excel_sheet(
        ws2,
        headers=["福利项目", "适用条件", "年度或单次标准", "发放与报销方式", "细则备注"],
        rows=[
            [
                "通讯补贴",
                "正式员工（入职次月生效）",
                "研发与销售岗 200 元/月，职能岗 100 元/月",
                "随月度工资合并发放",
                "通讯补贴按岗位序列分档发放，研发与销售岗位每月200元，其余职能岗位每月100元，无需提供话费发票。",
            ],
            [
                "年度健康体检",
                "入职满 3 个月正式员工",
                "员工本人 1200 元/年，可享 1 名家属 5 折团购价",
                "合作体检机构线上预约直接结算",
                "年度体检额度为1200元每人每年，未在当年11月30日前预约使用的体检名额自动作废且不折算现金。",
            ],
            [
                "司龄周年礼金",
                "在职满 1/3/5/10 周年员工",
                "1 周年 500 元，3 周年 1500 元，5 周年 3000 元，10 周年 8000 元",
                "司龄当月随工资发放并附纪念徽章",
                "员工满1周年发放500元礼金，满3周年发放1500元，满5周年发放3000元，满10周年发放8000元及定制金质徽章。",
            ],
            [
                "内部推荐奖金",
                "推荐候选人入职并通过试用期",
                "P5-P7 岗 3000 元，P8-P9 岗 6000 元，P10+ 岗 12000 元",
                "被推荐人转正次月发薪日一次性发放",
                "内部推荐奖金按录用岗位职级核定，P8至P9岗位奖励6000元，P10及以上高端岗位奖励12000元，HR部门招聘专员不参与。",
            ],
            [
                "专业认证与学习报销",
                "转正满 6 个月正式员工",
                "每年最高 4000 元（须与当前岗位强相关）",
                "通过考试取得证书后凭发票与证书报销",
                "学习认证年度上限4000元，涵盖云架构师、信息安全与项目管理等官方认证，未通过考试的报名费不予报销。",
            ],
            [
                "居家办公人体工学补贴",
                "获批远程办公或入职满 1 年研发人员",
                "每 3 年可申请一次，最高 1500 元",
                "凭个人抬头或公司抬头正规电子发票实报",
                "人体工学补贴可用于采购升降桌、人体工学椅或护眼显示器支架，单人每3年额度上限1500元。",
            ],
        ],
        col_widths=[22, 26, 34, 28, 62],
    )

    wb.save(out_path)
    _normalize_zip_timestamps(out_path, {"docProps/core.xml": _patch_core_xml_timestamps})
    return out_path


def _build_cs_sla_docx() -> Path:
    """生成 cs-02-sla-and-escalation.docx（客户分级 SLA、升级矩阵与服务补偿规范）。"""
    out_path = DOCS_DIR / "cs-02-sla-and-escalation.docx"
    doc = _configure_docx_doc()

    doc.add_heading("云帆智联客户服务等级协议（SLA）与工单升级规范（V2.6）", level=1)
    doc.add_paragraph(
        "生效日期：2026 年 2 月 1 日｜归口部门：客户成功与技术支持中心｜"
        "适用范围：云帆智联 SaaS 云平台全部付费及免费版订阅租户。"
    )

    doc.add_heading("一、故障严重等级（P1-P4）定义", level=2)
    doc.add_paragraph(
        "技术支持工单按业务影响范围划分为四个严重等级：P1（致命故障）指生产环境核心服务完全中断、大规模数据无法读写或出现安全泄露风险，且无可用临时替代方案；"
        "P2（严重故障）指核心功能严重降级、部分租户关键业务流程受阻，但存在临时规避措施；"
        "P3（一般故障）指非核心功能异常或偶发报错，不影响主业务链路正常运行；"
        "P4（咨询与建议）指日常操作咨询、配置指导、文档疑问及功能优化建议。"
    )

    doc.add_heading("二、四级支持架构与自动升级触发机制", level=2)
    doc.add_heading("2.1 支持层级职责", level=3)
    doc.add_paragraph(
        "云帆智联实行 L1 至 L3 三级联动外加高管应急通道的支持架构：L1 为一线客服与基础技术支持坐席，负责账户核验、常见配置排查与工单分类；"
        "L2 为资深技术支持工程师（TSE），负责日志分析、API 抓包复现、数据库只读诊断与临时规避方案输出；"
        "L3 为核心研发值班专家与 SRE 团队，负责代码热修、底层基础设施切换与数据修复。"
    )
    doc.add_heading("2.2 分版本响应与升级时限", level=3)
    doc.add_paragraph(
        "针对最高级别 P1 故障，各订阅版本的响应与升级标准如下：尊享版（Premier）客户享受 7×24 小时专线支持，5 分钟内首次响应，15 分钟内由专属技术客户经理（TAM）拉起联合战情室并直接接入 L3 值班专家；"
        "企业版（Enterprise）客户享受 7×24 小时响应，15 分钟内首次响应，若 30 分钟内未能缓解则自动升级至 L2 并抄送值班经理，目标在 2 小时内恢复服务或提供规避方案；"
        "专业版（Pro）客户在工作日 09:00 至 21:00 提供 1 小时内首次响应，4 小时未解决自动升级 L2；"
        "免费版（Free）客户仅支持社区工单与帮助中心自助排查，不承诺 SLA 响应时限。"
    )

    doc.add_heading("三、服务可用性承诺与服务补偿（Service Credit）规则", level=2)
    doc.add_heading("3.1 月度可用性与补偿阶梯", level=3)
    doc.add_paragraph(
        "云帆智联向企业版及尊享版付费客户承诺核心 API 与控制台月度服务可用性不低于 99.90%。"
        "若因云帆智联自身平台原因导致单月可用性未达标，客户可按以下阶梯申请服务补偿（Service Credit）："
        "月度可用性低于 99.90% 但不低于 99.50% 时，补偿受影响服务当月实付订阅费的 10%；"
        "月度可用性低于 99.50% 但不低于 99.00% 时，补偿当月实付订阅费的 25%；"
        "月度可用性低于 99.00% 时，补偿当月实付订阅费的 50%。单月累计补偿上限不超过该服务当月实付月费的 50%。"
    )
    doc.add_heading("3.2 补偿申请窗口与免责情形", level=3)
    doc.add_paragraph(
        "客户须在故障发生所在自然月的次月 15 日 23:59 前通过控制台提交正式补偿申请工单，并注明故障起止时间与受影响的租户 ID；"
        "逾期未申请视为自动放弃当月补偿。服务补偿经核实批准后，统一以代金券或账单抵扣额度形式抵扣后续续费或升级账单，不支持折现或退回银行账户。"
    )
    doc.add_paragraph(
        "以下情形导致的不可用不计入 SLA 违约统计：提前至少 72 小时在状态页及邮件公告的计划内维护窗口、"
        "客户自身网络波动或第三方云厂商区域级骨干网中断、客户违规触发限流风控或超额调用导致的拒绝服务、"
        "以及免费版或公测 Beta 功能模块的停机维护。"
    )

    doc.add_heading("四、客户隐私保护与数据访问边界", level=2)
    doc.add_paragraph(
        "在处理任何级别工单过程中，客服与技术支持人员严禁以任何形式向客户索要明文登录密码、API Secret 明文、多因素动态验证码或完整银行卡号。"
        "如因深度排障需要进入客户租户空间或导出脱敏诊断日志，必须由客户方主管理员在工单中回复明确书面授权，"
        "临时排查权限有效期不得超过 24 小时，导出的诊断日志包须在问题关闭后 7 个自然日内从支持系统彻底销毁。"
    )

    doc.save(out_path)
    _normalize_zip_timestamps(out_path, {"docProps/core.xml": _patch_core_xml_timestamps})
    return out_path


def _build_cs_membership_xlsx() -> Path:
    """生成 cs-03-membership-and-billing.xlsx（套餐权益与计费对比 + 工单补偿与售后时效表）。"""
    out_path = DOCS_DIR / "cs-03-membership-and-billing.xlsx"
    wb = Workbook()
    wb.properties.creator = DOC_AUTHOR
    wb.properties.created = FIXED_TIMESTAMP
    wb.properties.modified = FIXED_TIMESTAMP

    ws1 = wb.active
    ws1.title = "套餐权益与计费对比"
    _style_excel_sheet(
        ws1,
        headers=[
            "订阅版本",
            "标准月费(元/月)",
            "年付折扣与年费(元/年)",
            "最大成员席位数",
            "开放 API 配额(QPS)",
            "审计日志留存天数",
            "SSO 单点登录",
            "核心权益说明",
        ],
        rows=[
            [
                "免费版（Free）",
                0,
                "0（永久免费）",
                5,
                5,
                7,
                "不支持",
                "免费版支持最多5名成员与5QPS开放接口调用，审计日志留存7天，仅提供社区自助支持且不包含SLA可用性补偿。",
            ],
            [
                "专业版（Pro）",
                1999,
                "85折（20390 元/年）",
                50,
                50,
                90,
                "支持 OIDC",
                "专业版月费1999元，年付享85折优惠折合20390元每年，包含50席位、50QPS配额与90天审计日志留存，支持OIDC单点登录。",
            ],
            [
                "企业版（Enterprise）",
                8800,
                "85折（89760 元/年）",
                300,
                200,
                365,
                "支持 OIDC + SAML 2.0 + LDAP",
                "企业版月费8800元，提供300席位、200QPS基准并发与365天审计日志，完整支持SAML2.0与LDAP目录同步并享有99.90%SLA保障。",
            ],
            [
                "尊享版（Premier）",
                26000,
                "85折（265200 元/年）",
                2000,
                1000,
                1095,
                "全协议 + 私有部署对接",
                "尊享版月费26000元，支持2000席位、1000QPS高并发及1095天即3年审计日志归档，配备专属TAM与7x24小时5分钟极速响应。",
            ],
        ],
        col_widths=[20, 16, 22, 16, 18, 18, 24, 64],
    )

    ws2 = wb.create_sheet(title="工单补偿与售后时效表")
    _style_excel_sheet(
        ws2,
        headers=[
            "场景编号",
            "服务或故障场景",
            "免费版 / 专业版",
            "企业版（Enterprise）",
            "尊享版（Premier）",
            "时效与处理说明",
        ],
        rows=[
            [
                "SLA-P1",
                "P1 致命生产中断",
                "免费版不承诺 / 专业版 1 小时响应",
                "15 分钟响应 / 30 分钟升级 L2 / 2 小时目标恢复",
                "5 分钟响应 / 15 分钟建战情室直连 L3",
                "P1致命中断场景下尊享版5分钟内响应并由TAM15分钟内拉起战情室，企业版15分钟内响应并在30分钟未缓解时自动升级L2。",
            ],
            [
                "SLA-P2",
                "P2 核心功能严重降级",
                "免费版不承诺 / 专业版 4 小时响应",
                "1 小时响应 / 4 小时升级 L2 / 8 小时目标恢复",
                "30 分钟响应 / 2 小时升级 L3 / 4 小时目标恢复",
                "P2严重降级故障企业版1小时首次响应且4小时未解决升级L2，尊享版30分钟首次响应且4小时内给出修复或稳定规避方案。",
            ],
            [
                "SLA-P3",
                "P3 非核心功能异常",
                "工作日 24 小时内响应",
                "工作日 8 小时内响应",
                "工作日 4 小时内响应",
                "P3一般故障按工作日响应，企业版8小时内首次回复，尊享版4小时内首次回复并纳入下一迭代热修复排期。",
            ],
            [
                "BILL-01",
                "服务补偿工单审核周期",
                "不适用服务补偿",
                "提交后 5 个工作日内完成核验并入账抵扣",
                "提交后 3 个工作日内完成核验并入账抵扣",
                "服务补偿申请须于次月15日前提交，企业版5个工作日内完成审核入账，尊享版享3个工作日优先审核通道，仅抵扣后续账单。",
            ],
            [
                "BILL-02",
                "套餐升级与降级生效规则",
                "升级立即按日折算补差价生效",
                "升级即时生效；降级仅在当前计费周期结束后生效",
                "升级即时生效；降级须提前 15 天通知专属客户经理",
                "云帆订阅套餐升级立即生效并按当期剩余天数折算补差价，套餐降级在当前已付费周期结束后次日生效，不退还当期已付差额。",
            ],
        ],
        col_widths=[12, 22, 26, 32, 32, 64],
    )

    wb.save(out_path)
    _normalize_zip_timestamps(out_path, {"docProps/core.xml": _patch_core_xml_timestamps})
    return out_path


def _draw_box(
    draw: ImageDraw.ImageDraw,
    box: Tuple[int, int, int, int],
    title: str,
    subtitle: str,
    fill: str,
    outline: str,
    title_font: ImageFont.ImageFont,
    sub_font: ImageFont.ImageFont,
) -> None:
    draw.rounded_rectangle(box, radius=12, fill=fill, outline=outline, width=3)
    x1, y1, x2, y2 = box
    cx = (x1 + x2) // 2
    draw.text((cx, y1 + 22), title, fill="#111827", font=title_font, anchor="mm")
    if subtitle:
        draw.text((cx, y1 + 52), subtitle, fill="#374151", font=sub_font, anchor="mm")


def _draw_arrow(
    draw: ImageDraw.ImageDraw,
    start: Tuple[int, int],
    end: Tuple[int, int],
    color: str = "#1F2937",
    width: int = 3,
) -> None:
    draw.line([start, end], fill=color, width=width)
    ex, ey = end
    sx, sy = start
    if abs(ex - sx) >= abs(ey - sy):
        direction = 1 if ex > sx else -1
        pts = [(ex, ey), (ex - 10 * direction, ey - 6), (ex - 10 * direction, ey + 6)]
    else:
        direction = 1 if ey > sy else -1
        pts = [(ex, ey), (ex - 6, ey - 10 * direction), (ex + 6, ey - 10 * direction)]
    draw.polygon(pts, fill=color)


def _create_architecture_diagram_png(path: Path) -> None:
    """绘制『系统全链路调用与高可用架构图』内嵌 PNG。"""
    cjk_font = _find_cjk_font()
    use_cjk = cjk_font is not None
    header_font = _load_font(cjk_font, 24)
    title_font = _load_font(cjk_font, 17)
    sub_font = _load_font(cjk_font, 13)

    img = PILImage.new("RGB", (1120, 520), "#FFFFFF")
    draw = ImageDraw.Draw(img)
    draw.rectangle([8, 8, 1112, 512], outline="#CBD5E1", width=2)

    title_text = (
        "云帆智联核心业务全链路调用与高可用架构图"
        if use_cjk
        else "YunFan Cloud Core Service High-Availability Architecture"
    )
    draw.text((560, 36), title_text, fill="#0F172A", font=header_font, anchor="mm")

    # 第一行：主请求链路
    boxes_top = [
        ((40, 90, 250, 175), "边缘 WAF / API 网关" if use_cjk else "Edge WAF / Gateway", "HMAC签验 + 令牌桶限流" if use_cjk else "HMAC + Token Bucket", "#EFF6FF", "#2563EB"),
        ((300, 90, 510, 175), "统一鉴权中心" if use_cjk else "Auth Center", "JWT/SaToken + 白名单" if use_cjk else "Token + IP Whitelist", "#F0FDF4", "#16A34A"),
        ((560, 90, 790, 175), "业务编排核心层" if use_cjk else "Core Orchestration", "订单 / 工单 / 熔断降级" if use_cjk else "Order / Ticket / Circuit", "#FFF7ED", "#EA580C"),
        ((840, 90, 1080, 175), "异步事件总线 Kafka" if use_cjk else "Kafka Event Bus", "削峰填谷 + 审计落盘" if use_cjk else "Async Peak Shaving", "#FAF5FF", "#7C3AED"),
    ]
    for box, t, s, fl, ol in boxes_top:
        _draw_box(draw, box, t, s, fl, ol, title_font, sub_font)

    _draw_arrow(draw, (250, 132), (300, 132))
    _draw_arrow(draw, (510, 132), (560, 132))
    _draw_arrow(draw, (790, 132), (840, 132))

    # 第二行：存储与防护层
    boxes_bottom = [
        ((120, 290, 410, 390), "Redis Cluster 缓存层" if use_cjk else "Redis Cluster Cache", "布隆过滤器 + 空值缓存60s + 互斥锁" if use_cjk else "Bloom + Null 60s + Mutex", "#FEF2F2", "#DC2626"),
        ((460, 290, 760, 390), "MySQL 主从 + 只读副本" if use_cjk else "MySQL Primary/Replica", "HikariCP连接池 + 慢SQL 500ms告警" if use_cjk else "HikariCP + SlowSQL 500ms", "#EFF6FF", "#1D4ED8"),
        ((810, 290, 1070, 390), "同城双活灾备中心" if use_cjk else "Dual-AZ DR Center", "RPO <= 5min / RTO <= 15min" if use_cjk else "RPO<=5m / RTO<=15m", "#ECFDF5", "#059669"),
    ]
    for box, t, s, fl, ol in boxes_bottom:
        _draw_box(draw, box, t, s, fl, ol, title_font, sub_font)

    _draw_arrow(draw, (640, 175), (265, 290))
    _draw_arrow(draw, (675, 175), (610, 290))
    _draw_arrow(draw, (760, 340), (810, 340))

    footer = (
        "注：核心读链路优先命中 Redis Cluster，写操作落 MySQL 主库并异步同步同城双活节点；触发熔断时直接返回降级码 YF-50301。"
        if use_cjk
        else "Note: Reads hit Redis first; writes go to MySQL primary and replicate to DR (RPO<=5m, RTO<=15m)."
    )
    draw.text((560, 462), footer, fill="#475569", font=sub_font, anchor="mm")
    img.save(path, format="PNG")


def _create_incident_swimlane_png(path: Path) -> None:
    """绘制『P1 线上故障应急处置泳道图』内嵌 PNG。"""
    cjk_font = _find_cjk_font()
    use_cjk = cjk_font is not None
    header_font = _load_font(cjk_font, 23)
    title_font = _load_font(cjk_font, 15)
    sub_font = _load_font(cjk_font, 12)

    img = PILImage.new("RGB", (1120, 420), "#FFFFFF")
    draw = ImageDraw.Draw(img)
    draw.rectangle([8, 8, 1112, 412], outline="#CBD5E1", width=2)

    title_text = (
        "P1 级线上故障应急处置六阶段标准流程（从告警到 COE 复盘）"
        if use_cjk
        else "P1 Production Incident Response 6-Stage Workflow"
    )
    draw.text((560, 36), title_text, fill="#0F172A", font=header_font, anchor="mm")

    stages = [
        ("1. 监控触发", "电话+短信+飞书强提醒", "#FEF2F2", "#DC2626"),
        ("2. 5分钟认领", "拉起战情群指定IC总指挥", "#FFF7ED", "#EA580C"),
        ("3. 优先止损", "降级/限流/5分钟内回滚", "#FEFCE8", "#CA8A04"),
        ("4. 根因定位", "trace_id与慢SQL下钻", "#EFF6FF", "#2563EB"),
        ("5. 恢复验证", "15分钟观察错误率归零", "#F0FDF4", "#16A34A"),
        ("6. 48小时复盘", "输出无指责COE与Action", "#FAF5FF", "#7C3AED"),
    ]
    stages_en = [
        ("1. Alerting", "Phone+SMS+IM P1", "#FEF2F2", "#DC2626"),
        ("2. Ack <=5m", "War Room + IC", "#FFF7ED", "#EA580C"),
        ("3. Mitigate", "Degrade / Rollback", "#FEFCE8", "#CA8A04"),
        ("4. Root Cause", "trace_id + SlowSQL", "#EFF6FF", "#2563EB"),
        ("5. Verify", "15m Metric Check", "#F0FDF4", "#16A34A"),
        ("6. COE <=48h", "Blameless Postmortem", "#FAF5FF", "#7C3AED"),
    ]
    items = stages if use_cjk else stages_en

    # 两行三列布局
    coords = [
        (45, 95, 345, 190),
        (410, 95, 710, 190),
        (775, 95, 1075, 190),
        (775, 255, 1075, 350),
        (410, 255, 710, 350),
        (45, 255, 345, 350),
    ]
    for (box, (t, s, fl, ol)) in zip(coords, items):
        _draw_box(draw, box, t, s, fl, ol, title_font, sub_font)

    _draw_arrow(draw, (345, 142), (410, 142))
    _draw_arrow(draw, (710, 142), (775, 142))
    _draw_arrow(draw, (925, 190), (925, 255))
    _draw_arrow(draw, (775, 302), (710, 302))
    _draw_arrow(draw, (410, 302), (345, 302))

    note = (
        "核心原则：先止损后追因；严禁在未恢复业务前长时间线上排查；所有 P1 故障必须由值班 IC 统筹对外通报。"
        if use_cjk
        else "Principle: Mitigate first, investigate second; IC leads external status updates."
    )
    draw.text((560, 386), note, fill="#475569", font=sub_font, anchor="mm")
    img.save(path, format="PNG")


def _create_canary_diagram_png(path: Path) -> None:
    """绘制『金丝雀发布与自动回滚决策流程图』内嵌 PNG。"""
    cjk_font = _find_cjk_font()
    use_cjk = cjk_font is not None
    header_font = _load_font(cjk_font, 23)
    title_font = _load_font(cjk_font, 15)
    sub_font = _load_font(cjk_font, 12)

    img = PILImage.new("RGB", (1120, 420), "#FFFFFF")
    draw = ImageDraw.Draw(img)
    draw.rectangle([8, 8, 1112, 412], outline="#CBD5E1", width=2)

    title_text = (
        "金丝雀四阶段灰度发布与自动回滚决策流程图"
        if use_cjk
        else "Canary 4-Stage Rollout and Auto-Rollback Decision Flow"
    )
    draw.text((560, 36), title_text, fill="#0F172A", font=header_font, anchor="mm")

    stages = [
        ((40, 95, 240, 185), "灰度 5%" if use_cjk else "Canary 5%", "观察 >= 10 分钟" if use_cjk else "Observe >=10m", "#EFF6FF", "#2563EB"),
        ((295, 95, 495, 185), "灰度 25%" if use_cjk else "Canary 25%", "观察 >= 15 分钟" if use_cjk else "Observe >=15m", "#EFF6FF", "#2563EB"),
        ((550, 95, 750, 185), "灰度 50%" if use_cjk else "Canary 50%", "观察 >= 15 分钟" if use_cjk else "Observe >=15m", "#EFF6FF", "#2563EB"),
        ((805, 95, 1080, 185), "全量 100% 发布" if use_cjk else "Full 100% Release", "旧版镜像保留 >= 7 天" if use_cjk else "Keep prev image 7d", "#F0FDF4", "#16A34A"),
    ]
    for box, t, s, fl, ol in stages:
        _draw_box(draw, box, t, s, fl, ol, title_font, sub_font)

    _draw_arrow(draw, (240, 140), (295, 140))
    _draw_arrow(draw, (495, 140), (550, 140))
    _draw_arrow(draw, (750, 140), (805, 140))

    # 回滚红线框
    rollback_box = (170, 260, 950, 360)
    _draw_box(
        draw,
        rollback_box,
        "触发任意红线 -> 5 分钟内执行 yf-ctl rollback 自动回滚" if use_cjk else "Threshold Breached -> Rollback within 5 min",
        "红线条件：5xx > 0.1% ｜ P99 > 400ms ｜ CPU > 70% 持续 3 分钟 ｜ Old Gen > 85%"
        if use_cjk
        else "5xx > 0.1% | P99 > 400ms | CPU > 70% (3m) | OldGen > 85%",
        "#FEF2F2",
        "#DC2626",
        title_font,
        sub_font,
    )
    _draw_arrow(draw, (140, 185), (300, 260), color="#DC2626")
    _draw_arrow(draw, (395, 185), (480, 260), color="#DC2626")
    _draw_arrow(draw, (650, 185), (650, 260), color="#DC2626")

    img.save(path, format="PNG")


def _pdf_styles():
    pdfmetrics.registerFont(UnicodeCIDFont("STSong-Light"))
    title_style = ParagraphStyle(
        "EnterprisePdfTitle",
        fontName="STSong-Light",
        fontSize=16,
        leading=22,
        spaceAfter=10,
    )
    h2_style = ParagraphStyle(
        "EnterprisePdfH2",
        fontName="STSong-Light",
        fontSize=13,
        leading=18,
        spaceBefore=10,
        spaceAfter=6,
    )
    body_style = ParagraphStyle(
        "EnterprisePdfBody",
        fontName="STSong-Light",
        fontSize=10.5,
        leading=17,
        spaceAfter=6,
    )
    caption_style = ParagraphStyle(
        "EnterprisePdfCaption",
        fontName="STSong-Light",
        fontSize=9.5,
        leading=14,
        spaceBefore=2,
        spaceAfter=8,
    )
    return title_style, h2_style, body_style, caption_style


def _build_ops_architecture_pdf() -> Path:
    """生成 ops-02-incident-architecture-guide.pdf（含 2 张自绘 PNG 架构/应急图）。"""
    out_path = DOCS_DIR / "ops-02-incident-architecture-guide.pdf"
    title_style, h2_style, body_style, caption_style = _pdf_styles()

    with tempfile.TemporaryDirectory() as tmp_dir:
        arch_png = Path(tmp_dir) / "arch.png"
        swim_png = Path(tmp_dir) / "swimlane.png"
        _create_architecture_diagram_png(arch_png)
        _create_incident_swimlane_png(swim_png)

        pdf = SimpleDocTemplate(
            str(out_path),
            pagesize=A4,
            leftMargin=2.0 * cm,
            rightMargin=2.0 * cm,
            topMargin=2.0 * cm,
            bottomMargin=2.0 * cm,
            title="云帆智联高可用架构与故障应急指南",
            author=DOC_AUTHOR,
            invariant=1,
        )

        story = [
            Paragraph("云帆智联高可用架构与核心故障应急指南（V3.0）", title_style),
            Paragraph(
                "本文档面向云帆智联研发与 SRE 团队，规范核心服务的高可用拓扑、缓存防护、数据库治理及 P1 故障应急处置流程。",
                body_style,
            ),
            Paragraph("一、全链路高可用调用拓扑", h2_style),
            Paragraph(
                "所有外部请求首先经过边缘 WAF 与 API 网关完成签名校验和令牌桶限流，随后由统一鉴权中心核验会话令牌与租户 IP 白名单，"
                "再进入业务编排核心层执行订单与工单处理。高频读流量优先命中 Redis Cluster，写操作提交至 MySQL 主库并通过 Kafka 异步解耦审计日志与通知事件。",
                body_style,
            ),
            RLImage(str(arch_png), width=16.2 * cm, height=7.5 * cm),
            Paragraph("图 1：云帆智联核心业务全链路调用与高可用架构图", caption_style),
            Paragraph("二、缓存穿透、击穿与雪崩防护规范", h2_style),
            Paragraph(
                "针对恶意查询不存在主键引发的缓存穿透问题，核心读接口必须在前置层部署布隆过滤器（Bloom Filter），"
                "并对未命中的空查询写入短期空值缓存，空值缓存 TTL 统一设定为 60 秒以防穿透击垮数据库。"
                "针对热点 Key 过期瞬间引发的缓存击穿问题，必须使用基于 Redis 的分布式互斥锁控制单线程回源重建，其余并发请求短暂退避重试或返回兜底快照。"
                "为防止大批量 Key 同时失效造成缓存雪崩，所有业务缓存的过期时间必须在基准 TTL 上叠加 10% 至 20% 的随机抖动偏移量。",
                body_style,
            ),
            Paragraph("三、数据库连接池与慢查询治理", h2_style),
            Paragraph(
                "微服务使用 HikariCP 连接池访问 MySQL 时，单实例最大连接数建议按数据库宿主机 CPU 核数乘以 2 加 1 的公式估算并结合实例总数上限收敛，严禁盲目配置上百个空闲连接。"
                "应用层单条 SQL 执行超时硬上限设置为 3000 毫秒；数据库代理层将执行耗时超过 500 毫秒的语句标记为慢 SQL 并自动推送告警至对应研发群。"
                "超过 500 万行的大表结构变更（DDL）严禁直接执行原生 ALTER TABLE 锁表语句，必须通过在线无锁变更工具（如 gh-ost）在凌晨 02:00 至 05:00 业务低峰窗口内实施。",
                body_style,
            ),
            Paragraph("四、容灾指标与 P1 故障应急处置", h2_style),
            Paragraph(
                "核心交易与租户元数据链路采用同城双活加异地冷备架构，容灾目标严格满足恢复点目标 RPO 不超过 5 分钟、恢复时间目标 RTO 不超过 15 分钟；"
                "平台基础团队每季度必须开展至少一次真实流量切流的同城双活切换演练并留存演练报告。"
                "发生 P1 级生产故障时，值班工程师须遵循“先止损后追因”原则，5 分钟内认领告警并指定事件总指挥（IC），"
                "故障完全恢复后 48 小时内输出无指责复盘报告（COE）及带责任人的改进项。",
                body_style,
            ),
            RLImage(str(swim_png), width=16.2 * cm, height=6.1 * cm),
            Paragraph("图 2：P1 级线上故障应急处置六阶段标准流程泳道图", caption_style),
            Spacer(1, 0.2 * cm),
        ]
        pdf.build(story)

    return out_path


def _build_ops_deployment_pdf() -> Path:
    """生成 ops-03-deployment-and-alerts.pdf（含 1 张自绘金丝雀发布流程图）。"""
    out_path = DOCS_DIR / "ops-03-deployment-and-alerts.pdf"
    title_style, h2_style, body_style, caption_style = _pdf_styles()

    with tempfile.TemporaryDirectory() as tmp_dir:
        canary_png = Path(tmp_dir) / "canary.png"
        _create_canary_diagram_png(canary_png)

        pdf = SimpleDocTemplate(
            str(out_path),
            pagesize=A4,
            leftMargin=2.0 * cm,
            rightMargin=2.0 * cm,
            topMargin=2.0 * cm,
            bottomMargin=2.0 * cm,
            title="云帆智联发布准入、告警分级与日志合规规范",
            author=DOC_AUTHOR,
            invariant=1,
        )

        story = [
            Paragraph("云帆智联生产发布准入、告警分级与日志合规规范（V1.8）", title_style),
            Paragraph(
                "本文档定义代码合并上线前的质量门禁、金丝雀灰度流程、监控告警分级静默策略以及生产日志留存与敏感字段脱敏标准。",
                body_style,
            ),
            Paragraph("一、生产发布前质量门禁清单", h2_style),
            Paragraph(
                "任何合并至主干并准备发布到生产环境的变更必须同时满足三项自动化准入门禁："
                "第一，本次变更的增量代码单元测试行覆盖率不低于 80%；"
                "第二，依赖安全扫描零高危及严重级 CVE 漏洞（CVSS 评分 7.0 及以上必须升级修复或提交安全负责人签批的限时豁免）；"
                "第三，涉及数据库表结构变更的发布必须遵守向后兼容原则，先发扩展兼容结构再发应用代码，禁止在单次发布中直接删除旧版本仍在读写的列。",
                body_style,
            ),
            RLImage(str(canary_png), width=16.2 * cm, height=6.1 * cm),
            Paragraph("图 1：金丝雀四阶段灰度发布与自动回滚决策流程图", caption_style),
            Paragraph("二、监控告警分级与计划维护静默规则", h2_style),
            Paragraph(
                "平台监控告警按紧急程度分为三个等级：P1 级告警触发电话语音、短信与飞书群三重强提醒，若 5 分钟内未被认领则自动电话升级呼叫值班主管；"
                "P2 级告警触发飞书值班群提醒与短信通知，要求 30 分钟内响应排查；"
                "P3 级告警仅在飞书告警汇总频道每日定时汇总推送，不触发夜间电话或短信打扰。"
            , body_style),
            Paragraph(
                "因计划内变更或数据库割接需要配置告警静默规则的，单次静默窗口最长不得超过 4 小时，且必须在静默备注中填写已审批通过的变更单号（CHG 编号）；"
                "严禁对 P1 核心可用性探活告警设置无过期时间的永久静默。",
                body_style,
            ),
            Paragraph("三、生产日志留存周期与敏感信息脱敏", h2_style),
            Paragraph(
                "应用运行日志在 Elasticsearch 热节点保留 14 天以支持秒级在线检索，满 14 天后自动转存至对象存储冷归档保留 180 天后自动清理；"
                "涉及登录认证、权限变更、数据导出及资金结算的安全审计日志须完整保留 3 年（1095 天）以满足等保三级合规审计要求。"
                "所有业务日志在写入磁盘或上报日志采集器前，必须通过统一脱敏组件对手机号、身份证号、银行卡号、访问令牌及 API 密钥进行掩码替换，禁止打印明文凭据。",
                body_style,
            ),
        ]
        pdf.build(story)

    return out_path


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def main() -> None:
    DOCS_DIR.mkdir(parents=True, exist_ok=True)
    generated = [
        _build_hr_travel_docx(),
        _build_hr_expense_xlsx(),
        _build_cs_sla_docx(),
        _build_cs_membership_xlsx(),
        _build_ops_architecture_pdf(),
        _build_ops_deployment_pdf(),
    ]
    print("[INFO] generated enterprise documents:")
    for path in generated:
        print(f"  - {path.relative_to(SUITE_DIR)} ({path.stat().st_size} bytes) sha256={sha256_file(path)}")

    print("[INFO] markdown documents:")
    for md in sorted(DOCS_DIR.glob("*.md")):
        print(f"  - {md.relative_to(SUITE_DIR)} ({md.stat().st_size} bytes) sha256={sha256_file(md)}")


if __name__ == "__main__":
    main()
