"""DNI (o cualquier carné) en una hoja A4: de las fotos del celular a un PDF listo para imprimir.

Cada foto: se detecta la tarjeta, se recorta y endereza, se pone derecha (si vino de cabeza) y se
aclara. Luego las dos caras van a una hoja A4 a su tamaño real (8,56 × 5,40 cm) o más grandes.
"""
import io
import os

import cv2
import numpy as np

from . import docdetect as D
from .common import UserError

MAX_PHOTO_SIDE = 3200


class Card:
    """Una cara del DNI: la foto, sus esquinas y cómo se ve ya procesada."""

    def __init__(self, path):
        self.path = path
        self.photo = load_photo(path)
        self.quad = None
        self.conf = 0.0
        self.base_rot = 0      # cuartos de vuelta puestos al detectar (texto de cabeza)
        self.user_rot = 0      # cuartos de vuelta que pidió el usuario
        self.flat = None       # tarjeta enderezada, sin rotar ni aclarar

    def detect(self, orient=True):
        self.quad, self.conf = D.find_quad(self.photo, "card")
        self.straighten(orient=orient)

    def straighten(self, orient=False):
        self.flat = D.straighten(self.photo, self.quad, "card")
        self.base_rot = 0
        if orient:
            try:
                _, flipped = D.auto_orient_card(D.enhance(self.flat, "auto"))
                self.base_rot = 2 if flipped else 0
            except Exception:
                self.base_rot = 0

    def set_quad(self, quad):
        self.quad = D.order_quad(quad)
        self.conf = 1.0
        self.straighten(orient=False)

    def rotate(self, quarter_turns=1):
        self.user_rot = (self.user_rot + quarter_turns) % 4

    def image(self, mode="auto", brightness=0, contrast=0):
        """La tarjeta lista: derecha, aclarada y siempre horizontal."""
        img = D.rotate(self.flat, self.base_rot + self.user_rot)
        img = D.enhance(img, mode, brightness, contrast)
        if img.shape[0] > img.shape[1]:
            img = cv2.rotate(img, cv2.ROTATE_90_CLOCKWISE)
        return img


def load_photo(path):
    """Carga la foto respetando el giro guardado por el celular (EXIF). Devuelve RGB."""
    try:
        from PIL import Image, ImageOps
        im = Image.open(path)
        im = ImageOps.exif_transpose(im).convert("RGB")
        rgb = np.asarray(im)
    except Exception:
        data = np.fromfile(path, dtype=np.uint8)
        bgr = cv2.imdecode(data, cv2.IMREAD_COLOR)
        if bgr is None:
            raise UserError(f"No se pudo abrir la foto «{os.path.basename(path)}».")
        rgb = cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB)
    h, w = rgb.shape[:2]
    if max(h, w) > MAX_PHOTO_SIDE:
        f = MAX_PHOTO_SIDE / max(h, w)
        rgb = cv2.resize(rgb, (int(w * f), int(h * f)), interpolation=cv2.INTER_AREA)
    return np.ascontiguousarray(rgb)


def page_image(cards, dpi=300, scale=1.0, layout="arriba", border=True):
    """Imagen de la hoja A4 con las tarjetas (para vista previa, JPG o impresión)."""
    lay, top = _layout(layout)
    page, _ = D.compose_a4(cards, dpi=dpi, scale=scale, layout=lay, top_mm=top, border=border)
    return page


def _layout(layout):
    if layout == "lado":
        return "horizontal", None
    if layout == "centro":
        return "vertical", "center"
    return "vertical", None


def fits_side_by_side(scale):
    return 2 * D.CARD_W_MM * scale + 12 <= D.A4_W_MM - 16


def save_pdf(cards, path, scale=1.0, layout="arriba", border=True, title="DNI"):
    """Guarda la hoja A4 en PDF: cada tarjeta como imagen nítida y el contorno como línea."""
    import pymupdf
    lay, top = _layout(layout)
    # se calculan las posiciones con una imagen pequeña (solo importan los rectángulos en mm)
    small = [cv2.resize(c, (86, 54)) for c in cards]
    _, rects = D.compose_a4(small, dpi=30, scale=scale, layout=lay, top_mm=top, border=False)
    doc = pymupdf.open()
    pt = 72.0 / 25.4
    page = doc.new_page(width=D.A4_W_MM * pt, height=D.A4_H_MM * pt)
    for img, (x, y, w, h) in zip(cards, rects):
        target_w = int(round(w / 25.4 * 300))
        target_h = int(round(h / 25.4 * 300))
        im = cv2.resize(img, (target_w, target_h),
                        interpolation=cv2.INTER_AREA if img.shape[1] > target_w else cv2.INTER_CUBIC)
        im = D.round_corners(im)
        ok, buf = cv2.imencode(".jpg", cv2.cvtColor(im, cv2.COLOR_RGB2BGR), [cv2.IMWRITE_JPEG_QUALITY, 92])
        if not ok:
            raise UserError("No se pudo preparar la imagen de la tarjeta.")
        rect = pymupdf.Rect(x * pt, y * pt, (x + w) * pt, (y + h) * pt)
        page.insert_image(rect, stream=buf.tobytes())
        if border:
            r = 0.04 * 1.6 * min(w, h)
            page.draw_rect(rect, color=(0.62, 0.62, 0.62), width=0.6, radius=(r / w, r / h))
    doc.set_metadata({"title": title, "creator": "MK PDF Studio"})
    tmp = path + ".tmp"
    doc.save(tmp, garbage=3, deflate=True)
    doc.close()
    os.replace(tmp, path)
    return path


def save_jpg(cards, path, scale=1.0, layout="arriba", border=True):
    from PIL import Image
    page = page_image(cards, dpi=300, scale=scale, layout=layout, border=border)
    Image.fromarray(page).save(path, "JPEG", quality=92, dpi=(300, 300))
    return path
