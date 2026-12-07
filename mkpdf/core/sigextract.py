"""Sacar una firma o un sello de una página de PDF (escaneada o digital).

La zona marcada se dibuja con la misma resolución con la que se escaneó la hoja (entre 300 y
600 ppp), para no perder trazos finos. Luego se le quita el fondo con ``bgremove``.
"""
import math

import numpy as np
import pymupdf

from .common import UserError, open_pdf

MIN_DPI = 300
MAX_DPI = 600
VECTOR_DPI = 450
MAX_SIDE = 3200


def open_document(path: str) -> pymupdf.Document:
    """Abre el PDF en memoria con todas las páginas derechas (sin rotación)."""
    doc = open_pdf(path)
    if doc.page_count == 0:
        doc.close()
        raise UserError("El documento no tiene páginas.")
    for page in doc:
        if page.rotation:
            try:
                page.remove_rotation()
            except Exception:
                pass
    return doc


def native_dpi(page: pymupdf.Page, rect: pymupdf.Rect) -> float:
    """Resolución (ppp) de la imagen escaneada que hay debajo de la zona, o 0 si no hay imagen."""
    best = 0.0
    try:
        infos = page.get_image_info()
    except Exception:
        return 0.0
    for info in infos:
        bb = pymupdf.Rect(info.get("bbox", (0, 0, 0, 0)))
        if bb.is_empty or bb.is_infinite or not bb.intersects(rect):
            continue
        w, h = info.get("width") or 0, info.get("height") or 0
        area_in = (bb.width / 72.0) * (bb.height / 72.0)
        if w and h and area_in > 0.01:
            best = max(best, math.sqrt(w * h / area_in))
    return best


def render_region(page: pymupdf.Page, rect, min_dpi=MIN_DPI, max_dpi=MAX_DPI, max_side=MAX_SIDE):
    """Devuelve (rgb, ppp) de la zona ``rect`` (en puntos de la página)."""
    rect = pymupdf.Rect(rect) & page.rect
    if rect.is_empty or rect.width < 3 or rect.height < 3:
        raise UserError("La zona marcada es muy pequeña. Encierra toda la firma o el sello.")
    dpi = native_dpi(page, rect)
    dpi = VECTOR_DPI if dpi <= 0 else min(max_dpi, max(min_dpi, dpi))
    longest = max(rect.width, rect.height) / 72.0 * dpi
    if longest > max_side:
        dpi = dpi * max_side / longest
    z = dpi / 72.0
    pix = page.get_pixmap(matrix=pymupdf.Matrix(z, z), clip=rect, alpha=False, colorspace=pymupdf.csRGB)
    arr = np.frombuffer(pix.samples, dtype=np.uint8).reshape(pix.height, pix.stride)[:, :pix.width * 3]
    return arr.reshape(pix.height, pix.width, 3).copy(), dpi


def width_cm(pixels: int, dpi: float) -> float:
    return pixels / max(dpi, 1.0) * 2.54
