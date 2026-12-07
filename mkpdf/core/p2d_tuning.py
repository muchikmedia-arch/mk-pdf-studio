"""Ajustes al motor pdf2docx para documentos de oficina en español.

- Párrafos justificados de dos renglones se mantienen justificados.
- Los ítems de listas numeradas (1., 2., a), •) no se juntan en un solo párrafo.
- Los bordes de un recuadro siempre se agrupan juntos (antes se podía perder una línea).
- Palabras que en el PDF están separadas solo por distancia (sin espacio) no se pegan
  en el Word (por ejemplo ": 12/11/2026" en boletas y facturas).
- Las columnas de las tablas guardan su ancho real, para que se vean bien también en
  LibreOffice, WPS y Google Docs (no solo en Word).
"""
import re

from pdf2docx.common import constants
from pdf2docx.common import docx as _docx_mod
from pdf2docx.common.Collection import Collection
from docx.oxml.ns import qn
from pdf2docx.common.share import TextAlignment
from pdf2docx.text import Lines as _lines_mod
from pdf2docx.text import TextBlock as _tb_mod
from pdf2docx.text.Lines import Lines
from pdf2docx.text import Line as _line_mod
from pdf2docx.table import TableBlock as _table_mod

_LIST_RE = re.compile(r"^\s*(\(?\d{1,2}[\.\)]|\(?[a-zA-Z][\)]|[a-z]\.|[•●▪■◦\-–—»✓])\s")
_MARKER_RE = re.compile(r"^\s*(\(?\d{1,2}[\.\)]|\(?[a-zA-Z][\)]|[a-z]\.|[•●▪■◦\-–—»✓])\s*$")
_applied = False


def _split_vertically_by_text(self, line_break_free_space_ratio: float, new_paragraph_free_space_ratio: float):
    rows = self.group_by_physical_rows()
    for row in rows:
        row.sort_in_line_order()
    num = len(rows)
    if num == 1:
        return rows
    W = max(row[-1].bbox[2] - row[0].bbox[0] for row in rows[1:])
    H = sum(row[0].bbox[3] - row[0].bbox[1] for row in rows) / num
    res = []
    lines = Lines()
    punc = tuple(constants.SENTENCE_END_PUNC)
    start_of_para = end_of_para = False
    start_of_sen = end_of_sen = False
    first = True
    for row in rows:
        row_text = "".join(l.text for l in row)
        end_of_sen = row_text.strip().endswith(punc)
        w = row[-1].bbox[2] - row[0].bbox[0]
        is_item = bool(_LIST_RE.match(row_text)) or (len(row) > 1 and bool(_MARKER_RE.match(row[0].text)))
        if not first and is_item:
            start_of_para = True
        elif end_of_sen and w / W <= 1.0 - line_break_free_space_ratio:
            end_of_para = True
        elif start_of_sen and (W - w) / H >= new_paragraph_free_space_ratio:
            start_of_para = True
        if end_of_para:
            lines.extend(row)
            res.append(lines)
            lines = Lines()
        elif start_of_para:
            if lines:
                res.append(lines)
            lines = Lines()
            lines.extend(row)
        else:
            lines.extend(row)
        start_of_sen = end_of_sen
        start_of_para = end_of_para = False
        first = False
    if lines:
        res.append(lines)
    return res


_orig_parse_alignment = _tb_mod.TextBlock._parse_alignment


def _parse_alignment(self, bbox, text_direction_param, line_separate_threshold,
                     lines_left_aligned_threshold, lines_right_aligned_threshold,
                     lines_center_aligned_threshold):
    alignment = _orig_parse_alignment(self, bbox, text_direction_param, line_separate_threshold,
                                      lines_left_aligned_threshold, lines_right_aligned_threshold,
                                      lines_center_aligned_threshold)
    try:
        if alignment == TextAlignment.LEFT:
            idx0, idx1, f = text_direction_param
            rows = self.lines.group_by_physical_rows()
            if len(rows) == 2:
                x1_first = rows[0][-1].bbox[idx1]
                x1_second = rows[1][-1].bbox[idx1]
                parent_right = bbox[idx1]
                # el primer renglón llega exacto al margen derecho y el segundo es más corto
                if abs(parent_right - x1_first) * f <= 2.5 and (x1_first - x1_second) * f > 10:
                    words = rows[0][0].text.split()
                    if len(words) > 4:
                        alignment = TextAlignment.JUSTIFY
    except Exception:
        pass
    return alignment


_orig_group_by_connectivity = Collection.group_by_connectivity


def _group_by_connectivity(self, dx: float, dy: float):
    """Agrupa elementos que se tocan (con tolerancia).

    El algoritmo original de pdf2docx a veces separa una línea de su recuadro cuando varias
    líneas empiezan exactamente en la misma posición, y ese borde se pierde en el Word.
    Aquí se usa un barrido simple por x con unión de conjuntos, que no falla en esos casos.
    """
    if dx < 0 or dy < 0:
        return _orig_group_by_connectivity(self, dx, dy)
    inst = list(self._instances)
    n = len(inst)
    parent = list(range(n))

    def find(i):
        while parent[i] != i:
            parent[i] = parent[parent[i]]
            i = parent[i]
        return i

    boxes = []
    for e in inst:
        x0, y0, x1, y1 = e.bbox
        boxes.append((x0 - dx, y0 - dy, x1 + dx, y1 + dy))
    active = []
    for i in sorted(range(n), key=lambda k: boxes[k][0]):
        x0, y0, x1, y1 = boxes[i]
        active = [j for j in active if boxes[j][2] >= x0]
        for j in active:
            if boxes[j][1] <= y1 and y0 <= boxes[j][3]:
                ri, rj = find(i), find(j)
                if ri != rj:
                    parent[ri] = rj
        active.append(i)
    groups = {}
    for i in range(n):
        groups.setdefault(find(i), []).append(i)
    return [self.__class__([inst[i] for i in g]) for g in sorted(groups.values(), key=lambda g: g[0])]


_orig_table_make_docx = _table_mod.TableBlock.make_docx


def _table_make_docx(self, table):
    """Además del contenido, escribe el ancho real de cada columna en la cuadrícula de la tabla.

    Word calcula las columnas a partir de cada celda, pero LibreOffice, WPS y Google Docs usan la
    cuadrícula (w:tblGrid), que pdf2docx deja con columnas iguales: ahí las tablas se deforman.
    """
    _orig_table_make_docx(self, table)
    try:
        n = self.num_cols
        bounds = [None] * (n + 1)
        for row in self._rows:
            for c, cell in enumerate(row):
                if not cell:
                    continue
                span = max(1, cell.merged_cells[1])
                x0, _, x1, _ = cell.bbox
                if bounds[c] is None:
                    bounds[c] = x0
                if c + span <= n and bounds[c + span] is None:
                    bounds[c + span] = x1
        if any(b is None for b in bounds):
            return
        widths = [max(1, int(round((bounds[i + 1] - bounds[i]) * 20))) for i in range(n)]
        grid = table._tbl.tblGrid
        cols = grid.findall(qn("w:gridCol"))
        if len(cols) == n:
            for gc, w in zip(cols, widths):
                gc.set(qn("w:w"), str(w))
    except Exception:
        pass


def _indent_table(table, indent: float):
    """Sangría de tabla en números enteros (algunos programas no aceptan decimales)."""
    tbl_pr = table._element.xpath("w:tblPr")
    if tbl_pr:
        e = _docx_mod.OxmlElement("w:tblInd")
        e.set(qn("w:w"), str(int(round(20 * indent))))
        e.set(qn("w:type"), "dxa")
        tbl_pr[0].append(e)


_orig_textblock_make_docx = _tb_mod.TextBlock.make_docx
_orig_line_make_docx = _line_mod.Line.make_docx


def _textblock_make_docx(self, p):
    """Marca las líneas que van en el mismo renglón que la anterior pero separadas por un hueco
    sin espacio, para escribir un espacio entre ambas."""
    try:
        prev = None
        for line in self.lines:
            line._mk_gap_space = None
            if prev is not None and not prev.line_break and not line.tab_stop and line.is_horizontal_text:
                if prev.spans and line.spans and _needs_space(prev.spans[-1], line.spans[0]):
                    line._mk_gap_space = prev.spans[-1]
            prev = line
    except Exception:
        pass
    return _orig_textblock_make_docx(self, p)


def _space_run(p, span):
    try:
        from docx.shared import Pt
        run = p.add_run(" ")
        if getattr(span, "font", None):
            run.font.name = span.font
        if getattr(span, "size", None):
            run.font.size = Pt(round(span.size * 2) / 2)
    except Exception:
        pass


def _needs_space(a, b):
    """¿Hay un hueco visible sin espacio entre dos textos del mismo renglón?"""
    ta, tb = getattr(a, "text", None), getattr(b, "text", None)
    if not ta or not tb or ta[-1].isspace() or tb[0].isspace():
        return False
    size = getattr(a, "size", 0) or (a.bbox.y1 - a.bbox.y0) * 0.75
    gap = b.bbox.x0 - a.bbox.x1
    overlap = min(a.bbox.y1, b.bbox.y1) - max(a.bbox.y0, b.bbox.y0)
    return overlap > 0.5 * min(a.bbox.height, b.bbox.height) and gap > 0.2 * size


def _line_make_docx(self, p):
    """Igual que pdf2docx, pero escribe un espacio donde el PDF solo separa los textos con distancia."""
    if self.tab_stop:
        for _ in range(self.tab_stop):
            p.add_run().add_tab()
    gap_span = getattr(self, "_mk_gap_space", None)
    if gap_span is not None:
        _space_run(p, gap_span)
    horizontal = getattr(self, "is_horizontal_text", True)
    prev = None
    for span in self.spans:
        if prev is not None and horizontal:
            try:
                if _needs_space(prev, span):
                    _space_run(p, prev)
            except Exception:
                pass
        span.make_docx(p)
        prev = span
    if self.line_break:
        p.add_run("\n")


def apply():
    global _applied
    if _applied:
        return
    Lines.split_vertically_by_text = _split_vertically_by_text
    _tb_mod.TextBlock._parse_alignment = _parse_alignment
    Collection.group_by_connectivity = _group_by_connectivity
    _table_mod.TableBlock.make_docx = _table_make_docx
    _docx_mod.indent_table = _indent_table
    _tb_mod.TextBlock.make_docx = _textblock_make_docx
    _line_mod.Line.make_docx = _line_make_docx
    _applied = True
