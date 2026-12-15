"""Herramienta: DNI (o carné) en una hoja A4, a partir de las fotos que llegan por WhatsApp."""
import os
import threading

import cv2
import numpy as np
from PySide6.QtCore import QObject, QPointF, QRectF, QSize, Qt, QTimer, Signal
from PySide6.QtGui import QColor, QImage, QPainter, QPainterPath, QPen, QPixmap
from PySide6.QtWidgets import (QApplication, QCheckBox, QComboBox, QDialog, QFileDialog, QFrame, QGridLayout,
                               QHBoxLayout, QLabel, QPushButton, QScrollArea, QSlider, QSpinBox, QVBoxLayout,
                               QWidget)

from . import theme
from .widgets import DropZone, ErrorPanel, ResultPanel, StepHeader, choose_output, file_filter, icon_button, inform
from ..config import settings
from ..core import docdetect as D
from ..core import idcard
from ..core.common import UserError

SIDES = ("Lado 1 (adelante)", "Lado 2 (atrás)")
MODES = [("auto", "Aclarar automáticamente (recomendado)"), ("original", "Sin cambios"),
         ("gris", "Escala de grises"), ("bn", "Blanco y negro (tipo fotocopia)")]
SIZES = [(100, "Tamaño real (8,6 × 5,4 cm)"), (125, "Un poco más grande (10,7 × 6,7 cm)"),
         (150, "Grande (12,8 × 8,1 cm)"), (200, "Muy grande (17,1 × 10,8 cm)"), (0, "Otro tamaño…")]
LAYOUTS = [("arriba", "Arriba de la hoja, una debajo de otra"), ("centro", "Al centro de la hoja"),
           ("lado", "Una al lado de la otra")]


def to_qimage(rgb):
    rgb = np.ascontiguousarray(rgb)
    h, w = rgb.shape[:2]
    return QImage(rgb.data, w, h, 3 * w, QImage.Format_RGB888).copy()


# ------------------------------------------------------------------ editor de esquinas
class CornerEditor(QWidget):
    """Foto con 4 círculos que se arrastran a las esquinas de la tarjeta, con lupa."""
    changed = Signal()
    R = 12

    def __init__(self, parent=None):
        super().__init__(parent)
        self.img = None
        self.rgb = None
        self.quad = None
        self.drag = -1
        self.setMinimumSize(QSize(theme.px(640), theme.px(460)))
        self.setMouseTracking(True)

    def set_image(self, rgb):
        self.rgb = rgb
        # se muestra aclarada (las fotos oscuras no dejan ver las esquinas); las coordenadas no cambian
        try:
            shown = D.enhance(rgb, "auto")
        except Exception:
            shown = rgb
        self.img = to_qimage(shown)
        self.update()

    def set_quad(self, q):
        self.quad = D.order_quad(q).astype(np.float32)
        self.update()

    def _geom(self):
        w, h = self.width() - 40, self.height() - 40
        iw, ih = self.img.width(), self.img.height()
        s = min(w / iw, h / ih)
        ox, oy = (self.width() - iw * s) / 2, (self.height() - ih * s) / 2
        return s, ox, oy

    def _to_view(self, p):
        s, ox, oy = self._geom()
        return QPointF(ox + p[0] * s, oy + p[1] * s)

    def _to_img(self, pos):
        s, ox, oy = self._geom()
        x = (pos.x() - ox) / s
        y = (pos.y() - oy) / s
        return np.array([min(max(x, 0), self.img.width() - 1), min(max(y, 0), self.img.height() - 1)], np.float32)

    def paintEvent(self, e):
        p = QPainter(self)
        p.setRenderHint(QPainter.Antialiasing, True)
        p.setRenderHint(QPainter.SmoothPixmapTransform, True)
        p.fillRect(self.rect(), QColor("#5C6573"))
        if self.img is None:
            return
        s, ox, oy = self._geom()
        target = QRectF(ox, oy, self.img.width() * s, self.img.height() * s)
        p.drawImage(target, self.img)
        if self.quad is None:
            return
        pts = [self._to_view(q) for q in self.quad]
        poly = QPainterPath()
        poly.moveTo(pts[0])
        for q in pts[1:]:
            poly.lineTo(q)
        poly.closeSubpath()
        dim = QPainterPath()
        dim.addRect(target)
        p.fillPath(dim.subtracted(poly), QColor(15, 20, 30, 120))
        accent = QColor(theme.colors()["accent"])
        p.setPen(QPen(accent, 2.6))
        p.setBrush(Qt.NoBrush)
        p.drawPath(poly)
        for i, q in enumerate(pts):
            p.setPen(QPen(accent, 3))
            p.setBrush(QColor(255, 255, 255, 200 if i != self.drag else 120))
            p.drawEllipse(q, self.R, self.R)
        if self.drag >= 0:
            self._loupe(p, pts[self.drag], self.quad[self.drag])
        p.end()

    def _loupe(self, p, view_pt, img_pt):
        """Lupa: muestra la esquina aumentada para ubicarla con precisión."""
        rad = theme.px(70)
        zoom = 3.0
        cx = view_pt.x() + (-rad - 30 if view_pt.x() > self.width() / 2 else rad + 30)
        cy = view_pt.y() + (-rad - 30 if view_pt.y() > self.height() / 2 else rad + 30)
        cx = min(max(cx, rad + 4), self.width() - rad - 4)
        cy = min(max(cy, rad + 4), self.height() - rad - 4)
        s, _, _ = self._geom()
        half = rad / (s * zoom)
        src = QRectF(img_pt[0] - half, img_pt[1] - half, 2 * half, 2 * half)
        circle = QPainterPath()
        circle.addEllipse(QPointF(cx, cy), rad, rad)
        p.save()
        p.setClipPath(circle)
        p.fillRect(QRectF(cx - rad, cy - rad, 2 * rad, 2 * rad), QColor("#5C6573"))
        p.drawImage(QRectF(cx - rad, cy - rad, 2 * rad, 2 * rad), self.img, src)
        p.restore()
        p.setPen(QPen(QColor("#FFFFFF"), 3))
        p.setBrush(Qt.NoBrush)
        p.drawEllipse(QPointF(cx, cy), rad, rad)
        p.setPen(QPen(QColor(theme.colors()["accent"]), 1.5))
        p.drawLine(QPointF(cx - 12, cy), QPointF(cx + 12, cy))
        p.drawLine(QPointF(cx, cy - 12), QPointF(cx, cy + 12))

    def mousePressEvent(self, e):
        if self.quad is None or e.button() != Qt.LeftButton:
            return
        pos = e.position()
        best, bd = -1, 1e9
        for i, q in enumerate(self.quad):
            v = self._to_view(q)
            d = (v.x() - pos.x()) ** 2 + (v.y() - pos.y()) ** 2
            if d < bd:
                best, bd = i, d
        if bd <= (self.R * 2.6) ** 2:
            self.drag = best
            self.update()

    def mouseMoveEvent(self, e):
        if self.drag < 0:
            if self.quad is not None:
                pos = e.position()
                near = any(((self._to_view(q).x() - pos.x()) ** 2 + (self._to_view(q).y() - pos.y()) ** 2)
                           <= (self.R * 2.6) ** 2 for q in self.quad)
                self.setCursor(Qt.SizeAllCursor if near else Qt.ArrowCursor)
            return
        self.quad[self.drag] = self._to_img(e.position())
        self.update()

    def mouseReleaseEvent(self, e):
        if self.drag >= 0:
            self.drag = -1
            self.quad = D.order_quad(self.quad)
            self.update()
            self.changed.emit()


class CornerDialog(QDialog):
    def __init__(self, card, parent=None):
        super().__init__(parent)
        self.setWindowTitle("Ajustar los bordes de la tarjeta")
        self.card = card
        lay = QVBoxLayout(self)
        lay.setContentsMargins(20, 16, 20, 16)
        hint = QLabel("Arrastra cada círculo a una esquina de la tarjeta. Mientras arrastras, la lupa te muestra "
                      "la esquina de cerca. Si la tarjeta tiene esquinas redondeadas, ponlo donde se juntarían "
                      "los bordes rectos.")
        hint.setWordWrap(True)
        hint.setObjectName("Muted")
        lay.addWidget(hint)
        self.editor = CornerEditor()
        self.editor.set_image(card.photo)
        self.editor.set_quad(card.quad if card.quad is not None else D.default_quad(*card.photo.shape[1::-1]))
        lay.addWidget(self.editor, 1)
        row = QHBoxLayout()
        again = icon_button("Detectar de nuevo", "magic", "Flat")
        again.clicked.connect(self.redetect)
        full = icon_button("Toda la foto", "fit", "Flat")
        full.clicked.connect(lambda: self.editor.set_quad(D.default_quad(*card.photo.shape[1::-1], margin=0.0)))
        row.addWidget(again)
        row.addWidget(full)
        row.addStretch(1)
        cancel = QPushButton("Cancelar")
        cancel.clicked.connect(self.reject)
        ok = icon_button("Listo", "check", "Primary")
        ok.clicked.connect(self.accept)
        row.addWidget(cancel)
        row.addWidget(ok)
        lay.addLayout(row)
        self.resize(theme.px(900), theme.px(680))

    def redetect(self):
        QApplication.setOverrideCursor(Qt.WaitCursor)
        try:
            q, _ = D.find_quad(self.card.photo, "card")
            self.editor.set_quad(q)
        finally:
            QApplication.restoreOverrideCursor()

    def quad(self):
        return self.editor.quad


# ------------------------------------------------------------------ cada cara
class CardSlot(QFrame):
    adjustRequested = Signal(int)
    rotateRequested = Signal(int)
    chooseRequested = Signal(int)
    removeRequested = Signal(int)

    def __init__(self, index, parent=None):
        super().__init__(parent)
        self.index = index
        self.setObjectName("Panel")
        lay = QVBoxLayout(self)
        lay.setContentsMargins(14, 12, 14, 12)
        lay.setSpacing(8)
        t = QLabel(SIDES[index])
        t.setObjectName("SectionTitle")
        lay.addWidget(t)
        self.preview = QLabel()
        self.preview.setAlignment(Qt.AlignCenter)
        self.preview.setMinimumHeight(theme.px(190))
        self.preview.setStyleSheet(f"background: {theme.colors()['bg']}; border-radius: 8px;")
        lay.addWidget(self.preview, 1)
        self.status = QLabel("")
        self.status.setWordWrap(True)
        self.status.setObjectName("Muted")
        lay.addWidget(self.status)
        self.empty_btn = icon_button(f"Elegir la foto del {SIDES[index].split(' (')[0].lower()}", "image", "Primary")
        self.empty_btn.clicked.connect(lambda: self.chooseRequested.emit(self.index))
        lay.addWidget(self.empty_btn)
        row = QHBoxLayout()
        self.adj = icon_button("Ajustar bordes", "crop")
        self.adj.clicked.connect(lambda: self.adjustRequested.emit(self.index))
        self.rot = icon_button("Girar", "rotr")
        self.rot.setToolTip("Gira la tarjeta un cuarto de vuelta")
        self.rot.clicked.connect(lambda: self.rotateRequested.emit(self.index))
        self.chg = icon_button("", "folder", "Flat")
        self.chg.setToolTip("Cambiar la foto")
        self.chg.clicked.connect(lambda: self.chooseRequested.emit(self.index))
        self.rm = icon_button("", "trash", "Flat")
        self.rm.setToolTip("Quitar esta cara")
        self.rm.clicked.connect(lambda: self.removeRequested.emit(self.index))
        for b in (self.adj, self.rot):
            row.addWidget(b)
        row.addStretch(1)
        row.addWidget(self.chg)
        row.addWidget(self.rm)
        lay.addLayout(row)
        self.buttons = (self.adj, self.rot, self.chg, self.rm)
        self.set_empty()

    def set_empty(self):
        self.preview.setPixmap(QPixmap())
        self.preview.setText("Sin foto")
        self.status.setText("")
        self.empty_btn.show()
        for b in self.buttons:
            b.hide()

    def set_busy(self, name):
        self.preview.setPixmap(QPixmap())
        self.preview.setText("Buscando los bordes…")
        self.status.setText(name)
        self.empty_btn.hide()
        for b in self.buttons:
            b.hide()

    def set_card(self, rgb, conf, name):
        img = to_qimage(D.round_corners(rgb))
        w = max(100, self.preview.width() - 16)
        h = max(80, self.preview.height() - 16)
        self.preview.setPixmap(QPixmap.fromImage(img.scaled(w, h, Qt.KeepAspectRatio, Qt.SmoothTransformation)))
        if conf < 0.45:
            self.status.setText("⚠ No se encontraron bien los bordes. Usa «Ajustar bordes» para marcar las "
                                "esquinas de la tarjeta.")
            self.status.setStyleSheet(f"color: {theme.colors()['danger']};")
        else:
            self.status.setText(f"Bordes detectados. Si algo no quedó bien, usa «Ajustar bordes». ({name})")
            self.status.setStyleSheet("")
        self.empty_btn.hide()
        for b in self.buttons:
            b.show()


class _Signals(QObject):
    ready = Signal(int, object)
    failed = Signal(int, str)


# ------------------------------------------------------------------ página
class DniPage(QWidget):
    backRequested = Signal()

    def __init__(self, parent=None):
        super().__init__(parent)
        self.setObjectName("Page")
        self.cards = [None, None]
        self._sig = _Signals()
        self._sig.ready.connect(self._card_ready)
        self._sig.failed.connect(self._card_failed)
        self._jobs = [0, 0]
        outer = QVBoxLayout(self)
        outer.setContentsMargins(0, 0, 0, 0)
        scroll = QScrollArea()
        scroll.setWidgetResizable(True)
        scroll.setFrameShape(QFrame.NoFrame)
        outer.addWidget(scroll)
        self.scroll = scroll
        inner = QWidget()
        inner.setObjectName("Page")
        scroll.setWidget(inner)
        center = QHBoxLayout(inner)
        center.setContentsMargins(24, 16, 24, 24)
        content = QWidget()
        content.setMaximumWidth(1060)
        center.addStretch(1)
        center.addWidget(content, 100)
        center.addStretch(1)
        body = QVBoxLayout(content)
        body.setSpacing(12)

        top = QHBoxLayout()
        back = icon_button("Volver", "back", "Flat")
        back.clicked.connect(self.backRequested)
        top.addWidget(back)
        top.addStretch(1)
        body.addLayout(top)
        t = QLabel("DNI en una hoja A4")
        t.setObjectName("PageTitle")
        body.addWidget(t)
        s = QLabel("Elige las fotos del DNI (o de cualquier carné) aunque vengan sobre una mesa, tela o cuaderno, "
                   "chuecas u oscuras. El programa recorta la tarjeta, la endereza, la aclara y pone las dos caras "
                   "en una hoja A4 a su tamaño real, lista para imprimir. Todo se hace en tu PC, sin internet.")
        s.setObjectName("Muted")
        s.setWordWrap(True)
        body.addWidget(s)

        body.addWidget(StepHeader(1, "Elige las fotos del DNI (las dos caras)"))
        self.drop = DropZone("images", True, "Arrastra aquí las 2 fotos del DNI (adelante y atrás)")
        self.drop.filesChosen.connect(self.add_files)
        body.addWidget(self.drop)

        self.step2 = StepHeader(2, "Revisa cada cara")
        body.addWidget(self.step2)
        grid = QHBoxLayout()
        self.slots = [CardSlot(0), CardSlot(1)]
        for sl in self.slots:
            sl.adjustRequested.connect(self.adjust)
            sl.rotateRequested.connect(self.rotate)
            sl.chooseRequested.connect(self.choose_one)
            sl.removeRequested.connect(self.remove)
            grid.addWidget(sl, 1)
        self.cards_box = QWidget()
        self.cards_box.setLayout(grid)
        grid.setContentsMargins(0, 0, 0, 0)
        body.addWidget(self.cards_box)

        self.step3 = StepHeader(3, "Aclarar y elegir el tamaño")
        body.addWidget(self.step3)
        self.panel = QFrame()
        self.panel.setObjectName("Panel")
        pl = QHBoxLayout(self.panel)
        pl.setContentsMargins(18, 14, 18, 14)
        pl.setSpacing(18)
        form = QGridLayout()
        form.setVerticalSpacing(10)
        form.setHorizontalSpacing(10)
        r = 0
        form.addWidget(QLabel("Imagen:"), r, 0)
        self.mode = QComboBox()
        for k, txt in MODES:
            self.mode.addItem(txt, k)
        form.addWidget(self.mode, r, 1, 1, 2)
        r += 1
        form.addWidget(QLabel("Brillo:"), r, 0)
        self.bright = QSlider(Qt.Horizontal)
        self.bright.setRange(-50, 50)
        form.addWidget(self.bright, r, 1, 1, 2)
        r += 1
        form.addWidget(QLabel("Contraste:"), r, 0)
        self.contrast = QSlider(Qt.Horizontal)
        self.contrast.setRange(-50, 50)
        form.addWidget(self.contrast, r, 1, 1, 2)
        r += 1
        form.addWidget(QLabel("Tamaño:"), r, 0)
        self.size = QComboBox()
        for k, txt in SIZES:
            self.size.addItem(txt, k)
        form.addWidget(self.size, r, 1)
        self.custom = QSpinBox()
        self.custom.setRange(60, 230)
        self.custom.setValue(110)
        self.custom.setSuffix(" %")
        self.custom.hide()
        form.addWidget(self.custom, r, 2)
        r += 1
        form.addWidget(QLabel("Ubicación:"), r, 0)
        self.layout_cb = QComboBox()
        for k, txt in LAYOUTS:
            self.layout_cb.addItem(txt, k)
        form.addWidget(self.layout_cb, r, 1, 1, 2)
        r += 1
        self.border = QCheckBox("Contorno fino alrededor de cada cara (sirve de guía para recortar)")
        self.border.setChecked(True)
        form.addWidget(self.border, r, 0, 1, 3)
        r += 1
        self.size_note = QLabel("")
        self.size_note.setObjectName("Muted")
        self.size_note.setWordWrap(True)
        form.addWidget(self.size_note, r, 0, 1, 3)
        form.setRowStretch(r + 1, 1)
        form.setColumnStretch(1, 1)
        left = QWidget()
        left.setLayout(form)
        pl.addWidget(left, 3)
        self.page_view = QLabel()
        self.page_view.setAlignment(Qt.AlignCenter)
        self.page_view.setFixedSize(QSize(theme.px(250), theme.px(354)))
        self.page_view.setStyleSheet("background: #8A93A3; border-radius: 6px;")
        pl.addWidget(self.page_view, 0, Qt.AlignTop)
        body.addWidget(self.panel)

        self.step4 = StepHeader(4, "Guardar o imprimir")
        body.addWidget(self.step4)
        self.save_panel = QFrame()
        self.save_panel.setObjectName("Panel")
        sl = QHBoxLayout(self.save_panel)
        sl.setContentsMargins(18, 14, 18, 14)
        self.save_btn = icon_button("Guardar PDF", "save", "Primary")
        self.save_btn.clicked.connect(self.save_pdf)
        self.jpg_btn = icon_button("Guardar como imagen (JPG)", "image")
        self.jpg_btn.clicked.connect(self.save_jpg)
        self.print_btn = icon_button("Imprimir", "print")
        self.print_btn.clicked.connect(self.print_page)
        sl.addWidget(self.save_btn)
        sl.addWidget(self.jpg_btn)
        sl.addWidget(self.print_btn)
        sl.addStretch(1)
        body.addWidget(self.save_panel)

        self.error = ErrorPanel()
        body.addWidget(self.error)
        self.result = ResultPanel()
        self.result.againRequested.connect(self.reset)
        body.addWidget(self.result)
        body.addStretch(1)

        self.timer = QTimer(self)
        self.timer.setSingleShot(True)
        self.timer.setInterval(220)
        self.timer.timeout.connect(self.refresh)
        for w in (self.mode, self.size, self.layout_cb):
            w.currentIndexChanged.connect(self._changed)
        for w in (self.bright, self.contrast, self.custom):
            w.valueChanged.connect(lambda *_: self.timer.start())
        self.border.toggled.connect(lambda *_: self.timer.start())
        self._processed = [None, None]
        self._update_visibility()

    # --- archivos ---
    def add_files(self, files):
        files = [f for f in files if f]
        if not files:
            return
        if len(files) > 2:
            inform(self, "Solo dos fotos", "Se usarán las dos primeras fotos (adelante y atrás).")
            files = files[:2]
        free = [i for i in (0, 1) if self.cards[i] is None]
        targets = (free + [i for i in (0, 1) if i not in free])[:len(files)] if len(files) < 2 else [0, 1]
        for i, f in zip(targets, files):
            self.load(i, f)

    def choose_one(self, index):
        start = settings().get("last_dir") or os.path.expanduser("~")
        path, _ = QFileDialog.getOpenFileName(self, f"Foto del {SIDES[index].lower()}", start, file_filter("images"))
        if path:
            settings().set("last_dir", os.path.dirname(path))
            self.load(index, path)

    def load(self, index, path):
        self.error.hide()
        self.result.hide()
        self._jobs[index] += 1
        job = self._jobs[index]
        self.slots[index].set_busy(os.path.basename(path))
        self._update_visibility(force_cards=True)

        def run():
            try:
                card = idcard.Card(path)
                card.detect(orient=True)
                if job == self._jobs[index]:
                    self._sig.ready.emit(index, card)
            except UserError as e:
                self._sig.failed.emit(index, str(e))
            except Exception as e:
                self._sig.failed.emit(index, f"No se pudo procesar la foto: {e}")
        threading.Thread(target=run, daemon=True).start()

    def _card_ready(self, index, card):
        self.cards[index] = card
        self._processed[index] = None
        self._show_card(index)
        self._update_visibility()
        self.refresh()
        if all(c is not None for c in self.cards):
            QTimer.singleShot(80, lambda: self.scroll.ensureWidgetVisible(self.panel, 0, 40))

    def _card_failed(self, index, text):
        self.cards[index] = None
        self.slots[index].set_empty()
        self.error.show_error(text)
        self._update_visibility()

    def remove(self, index):
        self._jobs[index] += 1
        self.cards[index] = None
        self._processed[index] = None
        self.slots[index].set_empty()
        self._update_visibility()
        self.refresh()

    # --- ajustes por cara ---
    def adjust(self, index):
        card = self.cards[index]
        if card is None:
            return
        dlg = CornerDialog(card, self)
        if dlg.exec() == QDialog.Accepted:
            QApplication.setOverrideCursor(Qt.WaitCursor)
            try:
                card.set_quad(dlg.quad())
            finally:
                QApplication.restoreOverrideCursor()
            self._processed[index] = None
            self._show_card(index)
            self.refresh()

    def rotate(self, index):
        card = self.cards[index]
        if card is None:
            return
        card.rotate(1)
        self._processed[index] = None
        self._show_card(index)
        self.refresh()

    # --- vista ---
    def opts(self):
        return self.mode.currentData(), self.bright.value(), self.contrast.value()

    def scale(self):
        v = self.size.currentData()
        return (self.custom.value() if v == 0 else v) / 100.0

    def _changed(self, *_):
        self.custom.setVisible(self.size.currentData() == 0)
        self._processed = [None, None]
        self.timer.start()

    def _card_image(self, index):
        if self._processed[index] is None and self.cards[index] is not None:
            self._processed[index] = self.cards[index].image(*self.opts())
        return self._processed[index]

    def _show_card(self, index):
        card = self.cards[index]
        if card is None:
            self.slots[index].set_empty()
            return
        self.slots[index].set_card(self._card_image(index), card.conf, os.path.basename(card.path))

    def ready_cards(self):
        return [self._card_image(i) for i in (0, 1) if self.cards[i] is not None]

    def refresh(self):
        # las opciones de imagen cambian todas las caras
        self._processed = [None, None]
        for i in (0, 1):
            if self.cards[i] is not None:
                self._show_card(i)
        cards = self.ready_cards()
        sc = self.scale()
        lay = self.layout_cb.currentData()
        if not cards:
            self.page_view.setPixmap(QPixmap())
            return
        page = idcard.page_image(cards, dpi=40, scale=sc, layout=lay, border=self.border.isChecked())
        img = to_qimage(page)
        self.page_view.setPixmap(QPixmap.fromImage(img.scaled(self.page_view.width() - 12,
                                                              self.page_view.height() - 12,
                                                              Qt.KeepAspectRatio, Qt.SmoothTransformation)))
        w, h = D.CARD_W_MM * sc / 10, D.CARD_H_MM * sc / 10
        note = f"Cada cara medirá {w:.1f} × {h:.1f}".replace(".", ",") + " cm en la hoja A4."
        if lay == "lado" and len(cards) == 2 and not idcard.fits_side_by_side(sc):
            note += " A este tamaño no entran una al lado de otra: se ponen una debajo de otra."
        self.size_note.setText(note)

    def _update_visibility(self, force_cards=False):
        has = any(c is not None for c in self.cards)
        busy = any(s.preview.text() == "Buscando los bordes…" for s in self.slots)
        self.drop.setVisible(not (has or force_cards or busy))
        self.step2.setVisible(has or force_cards or busy)
        self.cards_box.setVisible(has or force_cards or busy)
        for w in (self.step3, self.panel, self.step4, self.save_panel):
            w.setVisible(has)

    # --- guardar ---
    def _src_for_name(self):
        for c in self.cards:
            if c is not None:
                return c.path
        return os.path.join(os.path.expanduser("~"), "DNI.jpg")

    def _check(self):
        cards = self.ready_cards()
        if not cards:
            inform(self, "Faltan las fotos", "Primero elige las fotos del DNI.")
            return None
        return cards

    def save_pdf(self):
        cards = self._check()
        if cards is None:
            return
        out = choose_output(self, self._src_for_name(), "DNI en A4", ".pdf", "Documento PDF (*.pdf)")
        if not out:
            return
        try:
            QApplication.setOverrideCursor(Qt.WaitCursor)
            idcard.save_pdf(cards, out, self.scale(), self.layout_cb.currentData(), self.border.isChecked())
        except Exception as e:
            self.error.show_error(f"No se pudo guardar el PDF: {e}")
            return
        finally:
            QApplication.restoreOverrideCursor()
        self._done(out, "La hoja A4 con el DNI está lista. Al imprimir, elige «Tamaño real» o «100 %» para "
                        "que salga del tamaño correcto.")

    def save_jpg(self):
        cards = self._check()
        if cards is None:
            return
        out = choose_output(self, self._src_for_name(), "DNI en A4", ".jpg", "Imagen JPG (*.jpg)")
        if not out:
            return
        try:
            QApplication.setOverrideCursor(Qt.WaitCursor)
            idcard.save_jpg(cards, out, self.scale(), self.layout_cb.currentData(), self.border.isChecked())
        except Exception as e:
            self.error.show_error(f"No se pudo guardar la imagen: {e}")
            return
        finally:
            QApplication.restoreOverrideCursor()
        self._done(out, "Se guardó la hoja A4 como imagen.")

    def print_page(self):
        cards = self._check()
        if cards is None:
            return
        from PySide6.QtGui import QPageLayout, QPageSize
        from PySide6.QtPrintSupport import QPrintDialog, QPrinter
        printer = QPrinter(QPrinter.HighResolution)
        printer.setPageSize(QPageSize(QPageSize.A4))
        printer.setPageOrientation(QPageLayout.Portrait)
        printer.setFullPage(True)
        printer.setDocName("DNI en A4")
        dlg = QPrintDialog(printer, self)
        dlg.setWindowTitle("Imprimir el DNI")
        if dlg.exec() != QDialog.Accepted:
            return
        QApplication.setOverrideCursor(Qt.WaitCursor)
        try:
            page = idcard.page_image(cards, dpi=300, scale=self.scale(), layout=self.layout_cb.currentData(),
                                     border=self.border.isChecked())
            img = to_qimage(page)
            p = QPainter(printer)
            # la hoja completa a escala 1:1 (A4 de 210 × 297 mm), sin «ajustar a la página»
            full = printer.pageLayout().fullRectPixels(printer.resolution())
            p.drawImage(QRectF(0, 0, full.width(), full.height()), img)
            p.end()
        except Exception as e:
            self.error.show_error(f"No se pudo imprimir: {e}")
            return
        finally:
            QApplication.restoreOverrideCursor()
        self.result.show_result("", "Se envió la hoja a la impresora.", title="Enviado a imprimir")

    def _done(self, path, text):
        self.error.hide()
        self.result.show_result(path, text)
        QTimer.singleShot(60, lambda: self.scroll.ensureWidgetVisible(self.result, 0, 40))
        if settings().get("open_when_done"):
            from .widgets import open_path
            open_path(path)

    def reset(self):
        for i in (0, 1):
            self._jobs[i] += 1
            self.cards[i] = None
            self.slots[i].set_empty()
        self._processed = [None, None]
        self.result.hide()
        self.error.hide()
        self.page_view.setPixmap(QPixmap())
        self._update_visibility()
