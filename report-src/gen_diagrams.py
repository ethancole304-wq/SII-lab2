# -*- coding: utf-8 -*-
"""Схемы работы МАС расписания. --png сохраняет PNG со схемой draw.io (Pillow)."""

import argparse
import math
import xml.etree.ElementTree as ET
from functools import lru_cache
from pathlib import Path
from urllib.parse import quote

OUT = Path(__file__).resolve().parent / "diagrams"
WIDTH = 1260
INK = "#212121"
GUIDE = "#696969"


class Diagram:
    def __init__(self, filename, title, columns, bottom):
        self.filename = filename
        self.source = ET.Element("mxfile", {"host": "app.diagrams.net"})
        page = ET.SubElement(self.source, "diagram", name=title, id="d1")
        model = ET.SubElement(page, "mxGraphModel", grid="0", page="0")
        self.root = ET.SubElement(model, "root")
        ET.SubElement(self.root, "mxCell", id="0")
        ET.SubElement(self.root, "mxCell", id="1", parent="0")
        for x, name in columns:
            self.line((x, 122), (x, bottom), arrow=False, dashed=True)
            size = 20 if "\n" in name else 22
            self.shape(x, 64, 218, 58, name, kind="ellipse", size=size, bold=True)
        self.label(WIDTH // 2, 10, WIDTH - 40, title, size=34, height=44, bold=True)

    def cell(self, **attributes):
        return ET.SubElement(self.root, "mxCell", id=str(len(self.root)), parent="1", **attributes)

    def shape(self, center, top, width, height, text, *, kind="box", size=22, bold=False):
        style = f"fontColor={INK};fontFamily=Arial;fontSize={size};whiteSpace=wrap;align=center;verticalAlign=middle;"
        style += "strokeWidth=1.5;"
        if kind == "text":
            style += "fillColor=none;strokeColor=none;labelBackgroundColor=#ffffff;"
        else:
            style += f"fillColor=#ffffff;strokeColor={INK};"
        if kind == "ellipse":
            style += "shape=ellipse;"
        elif kind == "diamond":
            style += "shape=rhombus;perimeter=rhombusPerimeter;"
        else:
            style += "rounded=0;"
        if bold:
            style += "fontStyle=1;"
        cell = self.cell(value=text, vertex="1", style=style)
        ET.SubElement(cell, "mxGeometry", x=str(center - width // 2), y=str(top), width=str(width),
                      height=str(height), attrib={"as": "geometry"})

    def label(self, center, top, width, text, *, size=21, height=27, bold=False):
        self.shape(center, top, width, height, text, kind="text", size=size, bold=bold)

    def line(self, *points, arrow=True, dashed=False):
        style = f"noEdgeStyle=1;rounded=0;strokeColor={INK};strokeWidth=1.5;"
        style += "endArrow=block;endFill=1;endSize=8;" if arrow else "endArrow=none;"
        if dashed:
            style += f"strokeColor={GUIDE};strokeWidth=1;dashed=1;dashPattern=4 5;"
        edge = self.cell(edge="1", style=style)
        geo = ET.SubElement(edge, "mxGeometry", relative="1", attrib={"as": "geometry"})
        for end, (x, y) in [("sourcePoint", points[0]), ("targetPoint", points[-1])]:
            ET.SubElement(geo, "mxPoint", x=str(x), y=str(y), attrib={"as": end})
        if len(points) > 2:
            bends = ET.SubElement(geo, "Array", attrib={"as": "points"})
            for x, y in points[1:-1]:
                ET.SubElement(bends, "mxPoint", x=str(x), y=str(y))

    def message(self, sender, receiver, y, text, *, size=21):
        self.line((sender, y), (receiver, y))
        self.label((sender + receiver) // 2, y - 28, abs(receiver - sender) - 8, text, size=size)

    def multicast(self, sender, near, far, y, text, *, size=21):
        # Один ACL-запрос. Короткая стрелка к ближней линии отмечает второго показанного адресата.
        self.message(sender, far, y, text, size=size)
        self.line((near, y), (near, y + 14))

    def collect_plans(self, left, group1, group2, top, *, aggregate=False):
        self.shape(left, top, 204, 174, "Ждёт итогов\nот всех групп\nи собирает планы", size=21)
        edge = left + 102
        self.message(group1, edge, top + 27, "Итог работы", size=20)
        self.message(group2, edge, top + 57, "Итоги работы" if aggregate else "Итог работы", size=20)
        self.multicast(edge, group1, group2, top + 87, "Запрос планов у всех групп")
        self.message(group1, edge, top + 122, "План группы", size=20)
        self.message(group2, edge, top + 157, "Планы групп" if aggregate else "План группы", size=20)

    def save(self, png):
        path = OUT / (self.filename + ".drawio")
        ET.indent(self.source, space="  ")
        xml = ET.tostring(self.source, encoding="unicode")
        if png:
            render_png(self.root, xml, path.with_suffix(".drawio.png"))
        path.write_text(xml + "\n", encoding="utf-8")
        print(path.name)


def render_png(root, xml, path):
    from PIL import Image, ImageDraw, ImageFont, PngImagePlugin

    scale, margin = 2, 16
    cells = list(root)[2:]
    height = max(int(c[0].get("y")) + int(c[0].get("height")) for c in cells if c.get("vertex"))
    image = Image.new("RGB", ((WIDTH + 2 * margin) * scale, (height + 2 * margin) * scale), "white")
    draw = ImageDraw.Draw(image)

    def px(value):
        return round((float(value) + margin) * scale)

    @lru_cache(maxsize=None)
    def font(size, bold):
        windows_font = Path("C:/Windows/Fonts") / ("arialbd.ttf" if bold else "arial.ttf")
        fallback = "DejaVuSans-Bold.ttf" if bold else "DejaVuSans.ttf"
        return ImageFont.truetype(str(windows_font) if windows_font.exists() else fallback, size * scale)

    for cell in cells:
        geo = cell[0]
        style = dict(pair.split("=", 1) for pair in cell.get("style").split(";") if "=" in pair)
        stroke = style["strokeColor"]
        width = round(float(style["strokeWidth"]) * scale)
        if cell.get("edge"):
            points = [geo.find('mxPoint[@as="sourcePoint"]'), *geo.findall('Array/mxPoint'),
                      geo.find('mxPoint[@as="targetPoint"]')]
            points = [(px(p.get("x")), px(p.get("y"))) for p in points]
            if style.get("dashed") == "1":
                (x, start), (_, end) = points
                for y in range(start, end, 9 * scale):
                    draw.line(((x, y), (x, min(y + 4 * scale, end))), fill=stroke, width=width)
            else:
                draw.line(points, fill=stroke, width=width, joint="curve")
            if style["endArrow"] == "block":
                start, end = points[-2:]
                angle = math.atan2(end[1] - start[1], end[0] - start[0])
                wings = [(end[0] - 11 * scale * math.cos(angle + a), end[1] - 11 * scale * math.sin(angle + a))
                         for a in (-0.44, 0.44)]
                draw.polygon([end, *wings], fill=stroke)
            continue

        x, y, w, h = [int(geo.get(key)) for key in ("x", "y", "width", "height")]
        bounds = px(x), px(y), px(x + w), px(y + h)
        center = px(x + w / 2), px(y + h / 2)
        outline = None if stroke == "none" else stroke
        if style.get("shape") == "ellipse":
            draw.ellipse(bounds, fill="white", outline=outline, width=width)
        elif style.get("shape") == "rhombus":
            draw.polygon([(center[0], bounds[1]), (bounds[2], center[1]), (center[0], bounds[3]),
                          (bounds[0], center[1])], fill="white", outline=outline, width=width)
        elif outline:
            draw.rectangle(bounds, fill="white", outline=outline, width=width)

        value = cell.get("value")
        typeface = font(int(style["fontSize"]), style.get("fontStyle") == "1")
        bbox = draw.multiline_textbbox(center, value, font=typeface, anchor="mm", align="center", spacing=5)
        if bbox[2] - bbox[0] > (w - 8) * scale or bbox[3] - bbox[1] > (h - 4) * scale:
            raise ValueError(f"Надпись выходит за границы блока ({w}×{h}): {value}")
        if not outline:
            draw.rectangle((bbox[0] - 4, bbox[1] - 2, bbox[2] + 4, bbox[3] + 2), fill="white")
        draw.multiline_text(center, value, font=typeface, fill=INK, anchor="mm", align="center", spacing=5)

    metadata = PngImagePlugin.PngInfo()
    metadata.add_text("mxGraphModel", quote(xml, safe=""), zip=True)
    image.save(path, pnginfo=metadata)


def stage1(png):
    dispatcher, group1, participants, rooms, group2 = 115, 365, 615, 865, 1115
    d = Diagram("01-etap-1-rasstanovka", "Этап 1. Параллельная расстановка",
                [(dispatcher, "Диспетчер"), (group1, "Агент одной\nгруппы"), (participants, "Участники"),
                 (rooms, "Аудитории"), (group2, "Агенты остальных\nпяти групп")], bottom=1430)

    d.shape(dispatcher, 142, 204, 128, "Ресурсы найдены\nЖдёт готовности\nвсех групп", size=21)
    d.multicast(217, group1, group2, 160, "Запрос готовности")
    d.message(group1, 217, 192, "Готовность", size=20)
    d.message(group2, 217, 224, "Готовность", size=20)
    d.multicast(217, group1, group2, 256, "Общий старт всем шести группам")
    d.shape(group1, 287, 246, 60, "Переговоры\nпо занятию")
    d.shape(group2, 287, 246, 60, "Каждый согласует\nсвои занятия")

    d.message(group1, participants, 379, "Запрос свободных пар", size=20)
    d.message(group2, participants, 411, "Запрос свободных пар", size=20)
    d.message(participants, group1, 443, "Свободные пары и цены", size=20)
    d.message(participants, group2, 443, "Свободные пары и цены", size=20)
    d.message(group1, rooms, 475, "Запрос предложений аудиториям")
    d.message(group2, rooms, 507, "Запрос предложений", size=20)
    d.message(rooms, group1, 539, "Предложения и отказы")
    d.message(rooms, group2, 539, "Предложения и отказы", size=20)
    d.shape(group1, 555, 246, 60, "Выбирает лучший\nдоступный вариант")
    d.shape(group2, 555, 246, 60, "Каждый выбирает\nлучший вариант")

    d.message(group1, rooms, 647, "Бронь аудитории")
    d.message(group2, rooms, 677, "Бронь аудитории", size=20)
    d.message(rooms, group1, 707, "Подтверждение или отказ")
    d.message(rooms, group2, 707, "Подтверждение или отказ", size=19)
    d.line((group1, 707), (group1, 717))
    d.shape(group1, 717, 258, 80, "Аудитория\nподтвердила?", kind="diamond", size=19)
    d.line((236, 757), (195, 757), (195, 1086), (group1, 1086), (group1, 1100))
    d.label(219, 728, 45, "Нет", size=19)
    d.line((group1, 797), (group1, 822), arrow=False)
    d.label(337, 793, 42, "Да", size=19)
    d.shape(group2, 727, 242, 60, "Каждый ждёт\nответ аудитории", size=21)
    d.message(group1, participants, 822, "Бронь у участников", size=20)
    d.message(group2, participants, 853, "Бронь у участников при подтверждении аудитории", size=19)
    d.message(participants, group1, 886, "Ответы на бронь", size=20)
    d.message(participants, group2, 886, "Ответы на бронь", size=20)
    d.line((group1, 886), (group1, 900))
    d.shape(group1, 900, 244, 78, "Бронь успешна?", kind="diamond", size=21)
    d.shape(group2, 916, 242, 58, "Каждый проверяет\nсвои брони", size=21)
    d.line((243, 939), (195, 939), arrow=False)
    d.label(219, 910, 45, "Нет", size=19)
    d.line((group1, 978), (group1, 1002))
    d.label(400, 975, 40, "Да", size=19)
    d.shape(group1, 1002, 246, 58, "Вносит занятие\nв мини-расписание", size=21)
    d.line((488, 1031), (557, 1031))
    d.shape(680, 1002, 246, 58, "Переходит к\nследующему занятию", size=21)

    d.label(285, 1060, 185, "Отказ или тайм-аут", size=18)
    d.shape(group1, 1100, 266, 52, "Снимает частичные\nновые брони", size=20)
    d.line((group1, 1152), (group1, 1164))
    d.shape(group1, 1164, 246, 72, "Остались попытки?", kind="diamond", size=20)
    d.line((242, 1200), (39, 1200), (39, 317), (242, 317))
    d.label(143, 1146, 205, "Да, после паузы\nДо 10 попыток всего", size=19, height=50)
    d.message(488, 554, 1200, "Нет", size=19)
    d.shape(687, 1171, 266, 58, "Занятие остаётся\nбез назначения", size=21)

    d.collect_plans(dispatcher, group1, group2, 1256, aggregate=True)
    d.line((dispatcher, 1430), (dispatcher, 1452))
    d.shape(dispatcher, 1452, 204, 44, "Этап улучшения")
    d.save(png)


def stage2(png):
    dispatcher, group1, group2, resources = 142, 462, 778, 1120
    start = 254
    d = Diagram("02-etap-2-optimizatsiya", "Этап 2. Параллельное улучшение",
                [(dispatcher, "Диспетчер"), (group1, "Инициатор\nпереноса"), (group2, "Организатор\nдругого занятия"),
                 (resources, "Агенты ресурсов")], bottom=1652)

    d.shape(dispatcher, 139, 204, 54, "Расписание\nпостроено", size=21)
    d.line((dispatcher, 193), (dispatcher, 219))
    d.shape(dispatcher, 219, 204, 64, "Общий старт\nулучшения", size=21)
    d.multicast(dispatcher + 102, group1, group2, start, "Всем шести группам")
    for group in (group1, group2):
        d.shape(group, 285, 250, 58, "Пересматривает\nсвои занятия")

    d.message(group1, resources, 373, "Запрос свободных пар и предложений аудиторий")
    d.message(resources, group1, 403, "Варианты и их цены")
    d.line((group1, 403), (group1, 416))
    d.shape(group1, 416, 254, 74, "Есть место дешевле?", kind="diamond", size=20)
    # При прямом переносе группа сразу переходит к тому же бронированию, что и после уступки.
    d.line((335, 453), (254, 453), (254, 1290), (group1, 1290))
    d.label(294, 424, 48, "Да", size=19)
    d.label(337, 484, 170, "Прямой перенос", size=19)
    d.line((group1, 490), (group1, 519), arrow=False)
    d.label(490, 488, 48, "Нет", size=19)
    d.message(group1, resources, 519, "Запрос занятости участников")
    d.message(resources, group1, 549, "Какие занятия занимают нужную пару")

    d.message(group1, group2, 579, "Запрос на уступку пары")
    d.message(group2, resources, 609, "Запрос пар и аудиторий")
    d.message(resources, group2, 639, "Варианты и их цены")
    d.message(group2, group1, 669, "Вариант переноса или отказ")
    d.line((group1, 669), (group1, 682))
    d.shape(group1, 682, 218, 66, "Все согласны?", kind="diamond", size=20)
    d.line((353, 715), (292, 715), (292, 883))
    d.label(322, 687, 45, "Нет", size=19)
    d.line((group1, 748), (group1, 777), arrow=False)
    d.label(434, 746, 45, "Да", size=19)
    d.message(group1, resources, 777, "Запрос оценки предложенных переносов")
    d.message(resources, group1, 807, "Изменения штрафов")
    d.line((group1, 807), (group1, 820))
    d.shape(group1, 820, 230, 68, "Штраф ниже?", kind="diamond", size=21)
    d.line((347, 854), (327, 854), (327, 883))
    d.label(327, 826, 42, "Нет", size=19)
    d.shape(354, 883, 176, 67, "Ищет другой\nвариант или\nсохраняет прежний", size=18)
    d.line((group1, 888), (group1, 924), arrow=False)
    d.message(group1, group2, 924, "Да, запрос переноса")
    d.message(group2, resources, 948, "Запрос новой брони")
    d.message(resources, group2, 978, "Подтверждения или отказы")
    d.line((group2, 978), (group2, 990))
    d.shape(group2, 990, 230, 70, "Бронь успешна?", kind="diamond", size=21)
    d.line((663, 1025), (625, 1025), (625, 1118), (670, 1118))
    d.label(644, 996, 45, "Нет", size=19)
    d.shape(group2, 1103, 216, 58, "Снимает частичные\nновые брони", size=19)
    d.message(670, 458, 1147, "Отказ после снятия", size=19)
    d.shape(360, 1116, 196, 62, "Прежнее место\nи завершённые\nпереносы сохраняются", size=17)
    d.line((group2, 1060), (group2, 1088), arrow=False)
    d.label(749, 1056, 45, "Да", size=19)
    d.message(group2, resources, 1088, "Снимает прежнюю бронь")
    d.line((913, 1088), (913, 1187), (group1, 1187))
    d.label(688, 1159, 246, "Перенос подтверждён", size=21)
    d.line((group1, 1187), (group1, 1200))
    d.shape(group1, 1200, 290, 80, "Все переносы\nподтверждены?", kind="diamond", size=19)
    d.line((607, 1240), (1225, 1240), (1225, 894), (group1, 894))
    d.label(906, 1212, 320, "Нет, следующий организатор", size=19)
    d.line((group1, 1280), (group1, 1318), arrow=False)
    d.label(488, 1272, 42, "Да", size=19)

    d.message(group1, resources, 1318, "Запрос брони нового места")
    d.message(resources, group1, 1348, "Подтверждения или отказы")
    d.line((group1, 1348), (group1, 1360))
    d.shape(group1, 1360, 230, 68, "Бронь успешна?", kind="diamond", size=21)
    d.message(577, 638, 1394, "Нет", size=19)
    d.shape(805, 1359, 334, 70, "Снимает частичные новые брони\nСохраняет прежнее назначение\nи выполненные переносы", size=18)
    d.line((group1, 1428), (group1, 1457), arrow=False)
    d.label(432, 1425, 45, "Да", size=19)
    d.message(group1, resources, 1457, "Освобождает прежнее место")

    d.collect_plans(dispatcher, group1, group2, 1478)
    d.line((dispatcher, 1652), (dispatcher, 1668))
    d.shape(dispatcher, 1668, 204, 44, "Считает штраф")
    d.line((dispatcher, 1712), (dispatcher, 1730))
    d.shape(dispatcher, 1730, 186, 66, "Ещё проход?", kind="diamond", size=20)
    d.line((49, 1763), (14, 1763), (14, start), (dispatcher - 102, start))
    d.label(32, 1734, 34, "Да", size=18)
    d.label(459, 1734, 436, "Новый проход, если штраф снизился,\nесть изменения и остались проходы", size=20, height=56)
    d.line((dispatcher, 1796), (dispatcher, 1819))
    d.label(178, 1792, 50, "Нет", size=19)
    d.shape(dispatcher, 1819, 204, 52, "Итоговое\nрасписание", size=21)
    d.save(png)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--png", action="store_true")
    args = parser.parse_args()
    OUT.mkdir(exist_ok=True)
    stage1(args.png)
    stage2(args.png)
