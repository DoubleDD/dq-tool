#!/usr/bin/env python3
"""生成「字段规范检查」完整回归测试的输入 Excel。

输出到 ../inputs/。主流程清单基于 2026-12-23 MySQL 冒烟清单重制：
表名读取列改为「中台表名」，并把「表英文名」故意写成不同值，以证明表名确实取自「中台表名」。
"""
from pathlib import Path

from openpyxl import Workbook
from openpyxl.styles import Font, PatternFill

OUT = Path(__file__).resolve().parent.parent / "inputs"
OUT.mkdir(parents=True, exist_ok=True)

HEADERS = [
    "序号", "系统", "数据库IP", "数据库模式", "表英文名", "中台表名", "表中文名",
    "表数据量", "表字段数量", "初步分类", "复核后分类", "是否涉及指标加工",
]

CATEGORIES = [
    ("A", "核心基础数据与主数据表:如测站基本属性、行政区划、流域/河道基础台账、核心业务实体档案等具备高复用价值的基础数据。"),
    ("B", "业务过程、监测实时与模型计算结果表:如预报调度模型输出、预警记录、业务流转与统计分析过程数据。"),
    ("C", "系统支撑、权限配置与运行日志表:如用户/角色/部门/菜单权限、字典配置、接口请求日志等技术支撑类表。"),
]


def make_book(rows, categories=CATEGORIES, main_headers=HEADERS, main_sheet="业务数据价值分类",
              cat_sheet="复核后分类", include_cat_sheet=True, include_cat_sheet_header=True):
    wb = Workbook()
    main = wb.active
    main.title = main_sheet
    main.append(main_headers)
    for row in rows:
        main.append(row)
    for cell in main[1]:
        cell.font = Font(bold=True)
        cell.fill = PatternFill("solid", fgColor="DDEBF7")
    if include_cat_sheet:
        cs = wb.create_sheet(cat_sheet)
        if include_cat_sheet_header:
            cs.append(["分类值", "说明"])
        for v, d in categories:
            cs.append([v, d])
    return wb


def save(wb, name):
    path = OUT / name
    wb.save(path)
    print("written", path)


def main():
    # ---- 1. 主流程（Excel 导入 → 分类复核 → 字段命名检查 → 两份导出）----
    wb = make_book([
        [1, "水库基准库系统", "127.0.0.1", "reservoir_base", "OLD_EN_NAME_BASE", "reservoir_base_info",
         "水库基础信息", 100, 16, "A", "A", "否"],
        [2, "水库厂商库系统", "127.0.0.1", "reservoir_vendor", "OLD_EN_NAME_VENDOR", "t_reservoir_info",
         "厂商水库信息", 100, 21, "B", "C", "否"],
        [3, "水库基准库系统", "127.0.0.1", "reservoir_base", "OLD_EN_NAME_TMP", "tmp_backup_01",
         "临时备份表", 50, 8, "C", "无价值", "否"],
    ])
    save(wb, "字段规范检查-回归主流程.xlsx")

    # ---- 2. 默认数据源回归（空 IP、空数据库模式；一条 IP 非空仍然走 IP 匹配）----
    wb = make_book([
        [1, "默认数据源回归系统", "", "", "IGNORED_EN_1", "reservoir_base_info",
         "水库基础信息", 100, 16, "A", "A", "否"],
        [2, "默认数据源回归系统", "127.0.0.1", "reservoir_vendor", "IGNORED_EN_2", "t_reservoir_info",
         "厂商水库信息", 100, 21, "B", "C", "否"],
    ])
    save(wb, "字段规范检查-默认数据源回归.xlsx")

    # ---- 3. 数据源消歧 / 缺失回归 ----
    wb = make_book([
        [1, "消歧回归系统", "127.0.0.1", "not_exist_db_xyz", "x1", "ghost_table_1",
         "消歧测试表", 1, 1, "A", "A", "否"],
        [2, "缺失回归系统", "10.255.255.1", "whatever", "x2", "ghost_table_2",
         "缺失测试表", 1, 1, "B", "B", "否"],
    ])
    save(wb, "字段规范检查-消歧与缺失回归.xlsx")

    # ---- 4. 反向用例 ----
    neg = OUT / "negative"
    neg.mkdir(exist_ok=True)

    def save_neg(wb_, name):
        p = neg / name
        wb_.save(p)
        print("written", p)

    # 4.1 缺「复核后分类」Sheet
    save_neg(make_book([
        [1, "回归系统", "127.0.0.1", "reservoir_base", "x", "reservoir_base_info", "表", 1, 1, "A", "A", "否"]
    ], include_cat_sheet=False), "negative-缺复核后分类Sheet.xlsx")

    # 4.2 缺「中台表名」列（只有旧列「表英文名」）
    headers = [h for h in HEADERS if h != "中台表名"]
    save_neg(make_book(
        [[1, "回归系统", "127.0.0.1", "reservoir_base", "reservoir_base_info", "表", 1, 1, "A", "A", "否"]],
        main_headers=headers), "negative-缺中台表名列.xlsx")

    # 4.3 复核后分类未定义
    save_neg(make_book([
        [1, "回归系统", "127.0.0.1", "reservoir_base", "x", "reservoir_base_info", "表", 1, 1, "A", "Z", "否"]
    ]), "negative-非法复核后分类.xlsx")

    # 4.4 系统为空
    save_neg(make_book([
        [1, "", "127.0.0.1", "reservoir_base", "x", "reservoir_base_info", "表", 1, 1, "A", "A", "否"]
    ]), "negative-系统为空.xlsx")

    # 4.5 全部「无价值」
    save_neg(make_book([
        [1, "回归系统", "127.0.0.1", "reservoir_base", "x", "reservoir_base_info", "表", 1, 1, "A", "无价值", "否"]
    ]), "negative-全无价值.xlsx")

    # 4.6 复核后分类 sheet 中分类值重复
    save_neg(make_book(
        [[1, "回归系统", "127.0.0.1", "reservoir_base", "x", "reservoir_base_info", "表", 1, 1, "A", "A", "否"]],
        categories=CATEGORIES + [("A", "重复的分类值说明")]), "negative-分类值重复.xlsx")

    # 4.7 复核后分类只有一个合法分类（至少需要 2 个）
    save_neg(make_book(
        [[1, "回归系统", "127.0.0.1", "reservoir_base", "x", "reservoir_base_info", "表", 1, 1, "A", "A", "否"]],
        categories=CATEGORIES[:1]), "negative-仅一个分类.xlsx")


if __name__ == "__main__":
    main()
