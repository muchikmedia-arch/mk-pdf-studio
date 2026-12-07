"""Vista de una página de PDF donde se marca una zona con el mouse (para sacar una firma o sello)."""
import pymupdf
from PySide6.QtCore import QPointF, QRectF, QSize, Qt, QTimer, Signal
from PySide6.QtGui import QColor, QImage, QPainter, QPainterPath, QPen, QPixmap
from PySide6.QtWidgets import QFrame, QHBoxLayout, QLabel, QScrollArea, QVBoxLayout, QWidget

from . import theme
from .widgets import icon_button

HANDLE = 9  # tamaño de las esquinas para agrandar o achicar el recuadro (px)


class PageCanvas(QWidget):
    """Dibuja la página y el recuadro marcado. La selección se guarda en puntos de la página."""
    selectionChanged = Signal()
    zoomRequested = Signal(int)

    def __init__(self, parent=None):
        super().__init__(parent)
        self.page = None
        self.scale = 1.0
        self.pix = QPixmap()
        self.sel = None  # QRectF en puntos
        self._mode = None
        self._anchor = QPointF()
        self._start_sel = None
        self.setMouseTracking(True)
        self.setCursor(Qt.CrossCursor)

    # --- dibujo de la página ---
    def set_page(self, page, scale):
        self.page = page
        self.scale = scale
        dpr = self.devicePixelRatioF() or 1.0
        z = scale * dpr
        pix = page.get_pixmap(matrix=pymupdf.Matrix(z, z), alpha=False, colorspace=pymupdf.csRGB)
        img = QImage(pix.samples, pix.width, pix.height, pix.stride, QImage.Format_RGB888).copy()
        self.pix = QPixmap.fromImage(img)
        self.pix.setDevicePixelRatio(dpr)
        self.setFixedSize(QSize(max(1, int(page.rect.width * scale)), max(1, int(page.rect.height * scale))))
        self.update()

    def clear(self):
        self.page = None
        self.sel = None
        self.pix = QPixmap()
        self.update()

    def _view_rect(self):
        if self.sel is None:
            return None
        s = self.scale
        return QRectF(self.sel.x() * s, self.sel.y() * s, self.sel.width() * s, self.sel.height() * s)

    def paintEvent(self, e):
        p = QPainter(self)
        p.fillRect(self.rect(), QColor("#FFFFFF"))
        if not self.pix.isNull():
            p.drawPixmap(0, 0, self.pix)
        r = self._view_rect()
        if r is not None and r.width() > 1 and r.height() > 1:
            p.setRenderHint(QPainter.Antialiasing, True)
            dim = QPainterPath()
            dim.addRect(QRectF(self.rect()))
            hole = QPainterPath()
            hole.addRect(r)
            p.fillPath(dim.subtracted(hole), QColor(20, 28, 45, 110))
            accent = QColor(theme.colors()["accent"])
            p.setPen(QPen(accent, 2.2))
            p.setBrush(Qt.NoBrush)
            p.drawRect(r)
            p.setPen(QPen(accent, 1.6))
            p.setBrush(QColor("#FFFFFF"))
            for c in (r.topLeft(), r.topRight(), r.bottomLeft(), r.bottomRight()):
                p.drawRect(QRectF(c.x() - HANDLE / 2, c.y() - HANDLE / 2, HANDLE, HANDLE))
        p.end()

    # --- mouse ---
    def _corner_at(self, pos):
        r = self._view_rect()
        if r is None:
            return None
        for name, c in (("tl", r.topLeft()), ("tr", r.topRight()), ("bl", r.bottomLeft()), ("br", r.bottomRight())):
            if abs(pos.x() - c.x()) <= HANDLE and abs(pos.y() - c.y()) <= HANDLE:
                return name
        if r.contains(pos):
            return "move"
        return None

    def _to_pts(self, pos):
        x = min(max(pos.x(), 0), self.width()) / self.scale
        y = min(max(pos.y(), 0), self.height()) / self.scale
        return QPointF(x, y)

    def mousePressEvent(self, e):
        if e.button() != Qt.LeftButton or self.page is None:
            return
        pos = e.position()
        hit = self._corner_at(pos)
        self._start_sel = QRectF(self.sel) if self.sel is not None else None
        if hit == "move":
            self._mode = "move"
            self._anchor = self._to_pts(pos)
        elif hit in ("tl", "tr", "bl", "br"):
            self._mode = "resize"
            r = self.sel
            opposite = {"tl": r.bottomRight(), "tr": r.bottomLeft(), "bl": r.topRight(), "br": r.topLeft()}[hit]
            self._anchor = QPointF(opposite)
        else:
            self._mode = "new"
            self._anchor = self._to_pts(pos)
            self.sel = QRectF(self._anchor, self._anchor)
        self.update()

    def mouseMoveEvent(self, e):
        pos = e.position()
        if self._mode is None:
            hit = self._corner_at(pos)
            if hit in ("tl", "br"):
                self.setCursor(Qt.SizeFDiagCursor)
            elif hit in ("tr", "bl"):
                self.setCursor(Qt.SizeBDiagCursor)
            elif hit == "move":
                self.setCursor(Qt.SizeAllCursor)
            else:
                self.setCursor(Qt.CrossCursor)
            return
        pt = self._to_pts(pos)
        if self._mode in ("new", "resize"):
            self.sel = QRectF(self._anchor, pt).normalized()
        elif self._mode == "move" and self._start_sel is not None:
            d = pt - self._anchor
            r = QRectF(self._start_sel).translated(d)
            pw, ph = self.page.rect.width, self.page.rect.height
            r.moveLeft(min(max(r.left(), 0), pw - r.width()))
            r.moveTop(min(max(r.top(), 0), ph - r.height()))
            self.sel = r
        self.update()

    def mouseReleaseEvent(self, e):
        if e.button() != Qt.LeftButton or self._mode is None:
            return
        self._mode = None
        if self.sel is not None and (self.sel.width() * self.scale < 8 or self.sel.height() * self.scale < 8):
            self.sel = self._start_sel  # fue solo un clic: se mantiene lo que había
            self.update()
            return
        self.update()
        if self.sel != self._start_sel:
            self.selectionChanged.emit()

    def wheelEvent(self, e):
        if e.modifiers() & Qt.ControlModifier:
            self.zoomRequested.emit(1 if e.angleDelta().y() > 0 else -1)
            e.accept()
            return
        super().wheelEvent(e)


class PageRegionPicker(QFrame):
    """Página del PDF con botones para cambiar de página y acercar, donde se marca la zona."""
    regionChosen = Signal()

    def __init__(self, parent=None):
        super().__init__(parent)
        self.setObjectName("Panel")
        self.doc = None
        self.index = 0
        self.scale = 1.0
        self._fit = True
        lay = QVBoxLayout(self)
        lay.setContentsMargins(14, 12, 14, 12)
        lay.setSpacing(8)
        bar = QHBoxLayout()
        self.prev_btn = icon_button("Anterior", "back", "Flat")
        self.prev_btn.clicked.connect(lambda: self.go(self.index - 1))
        self.next_btn = icon_button("Siguiente", "fwd", "Flat")
        self.next_btn.clicked.connect(lambda: self.go(self.index + 1))
        self.page_label = QLabel("")
        self.page_label.setObjectName("SectionTitle")
        bar.addWidget(self.prev_btn)
        bar.addWidget(self.page_label)
        bar.addWidget(self.next_btn)
        bar.addStretch(1)
        zo = icon_button("", "zoomout", "Flat")
        zo.setToolTip("Alejar")
        zo.clicked.connect(lambda: self.zoom(-1))
        zi = icon_button("", "zoomin", "Flat")
        zi.setToolTip("Acercar (también con Ctrl + rueda del mouse)")
        zi.clicked.connect(lambda: self.zoom(1))
        fit = icon_button("Ver toda la hoja", "fit", "Flat")
        fit.clicked.connect(self.fit)
        for b in (zo, zi, fit):
            bar.addWidget(b)
        lay.addLayout(bar)
        self.scroll = QScrollArea()
        self.scroll.setAlignment(Qt.AlignHCenter | Qt.AlignTop)
        self.scroll.setMinimumHeight(theme.px(560))
        self.scroll.setStyleSheet("QScrollArea { background: #8A93A3; border: none; }")
        holder = QWidget()
        holder.setStyleSheet("background: #8A93A3;")
        hl = QVBoxLayout(holder)
        hl.setContentsMargins(12, 12, 12, 12)
        self.canvas = PageCanvas()
        hl.addWidget(self.canvas, 0, Qt.AlignHCenter | Qt.AlignTop)
        self.scroll.setWidget(holder)
        self.scroll.setWidgetResizable(True)
        lay.addWidget(self.scroll, 1)
        self.canvas.selectionChanged.connect(self.regionChosen)
        self.canvas.zoomRequested.connect(self.zoom)
        self._resize_timer = QTimer(self)
        self._resize_timer.setSingleShot(True)
        self._resize_timer.setInterval(120)
        self._resize_timer.timeout.connect(lambda: self._fit and self.fit())

    def set_document(self, doc):
        self.doc = doc
        self.index = 0
        self.canvas.sel = None
        self.fit()

    def clear(self):
        self.doc = None
        self.canvas.clear()

    def page(self):
        return self.doc[self.index] if self.doc is not None else None

    def selection(self):
        if self.doc is None or self.canvas.sel is None:
            return None
        r = self.canvas.sel
        return self.index, pymupdf.Rect(r.left(), r.top(), r.right(), r.bottom())

    def go(self, i):
        if self.doc is None:
            return
        i = max(0, min(self.doc.page_count - 1, i))
        if i != self.index:
            self.index = i
            self.canvas.sel = None
        self._render()

    def _fit_scale(self):
        page = self.page()
        vw = self.scroll.viewport().width() - 26
        vh = self.scroll.viewport().height() - 26
        if page is None or vw <= 50:
            return 1.0
        return max(0.2, min(vw / page.rect.width, max(vh, 300) / page.rect.height))

    def fit(self):
        self._fit = True
        self.scale = self._fit_scale()
        self._render()

    def zoom(self, step):
        if self.doc is None:
            return
        self._fit = False
        self.scale = max(0.2, min(6.0, self.scale * (1.25 if step > 0 else 0.8)))
        self._render()

    def _render(self):
        page = self.page()
        if page is None:
            return
        self.canvas.set_page(page, self.scale)
        n = self.doc.page_count
        self.page_label.setText(f"Página {self.index + 1} de {n}")
        self.prev_btn.setEnabled(self.index > 0)
        self.next_btn.setEnabled(self.index < n - 1)
        for b in (self.prev_btn, self.next_btn):
            b.setVisible(n > 1)

    def resizeEvent(self, e):
        super().resizeEvent(e)
        if self.doc is not None and self._fit:
            self._resize_timer.start()
