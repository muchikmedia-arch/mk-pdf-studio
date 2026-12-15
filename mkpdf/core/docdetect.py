"""Detección de documentos en fotos: hojas y tarjetas (DNI), enderezado y aclarado.

Todo funciona sin internet. El mismo algoritmo se usa en la app Android (portado a Kotlin con
OpenCV), por eso está escrito con operaciones básicas de OpenCV.

Flujo:
    quad, conf = find_quad(rgb, kind="card")      # esquinas en la foto (tl, tr, br, bl)
    plano = warp(rgb, quad, *card_size())         # recorte enderezado
    plano = enhance(plano, "auto")                # aclarar si vino opaco u oscuro
"""
import math

import cv2
import numpy as np

CARD_W_MM, CARD_H_MM = 85.6, 53.98          # tamaño ISO de tarjetas (DNI, licencia, carné)
CARD_RATIO = CARD_W_MM / CARD_H_MM           # 1.586
A4_W_MM, A4_H_MM = 210.0, 297.0
WORK = 900                                   # tamaño de trabajo para detectar (px del lado mayor)
USE_LINES = False                            # rectas de Hough como candidatos extra


# ---------------------------------------------------------------- geometría
def order_quad(pts) -> np.ndarray:
    """Ordena 4 puntos como arriba-izq, arriba-der, abajo-der, abajo-izq."""
    p = np.asarray(pts, np.float32).reshape(4, 2)
    c = p.mean(axis=0)
    ang = np.arctan2(p[:, 1] - c[1], p[:, 0] - c[0])
    p = p[np.argsort(ang)]                   # orden horario empezando cerca de -180°
    s = p.sum(axis=1)
    k = int(np.argmin(s))                    # el de menor x+y es arriba-izquierda
    return np.roll(p, -k, axis=0)


def quad_sides(q):
    q = np.asarray(q, np.float32)
    return [float(np.linalg.norm(q[(i + 1) % 4] - q[i])) for i in range(4)]


def quad_angles(q):
    q = np.asarray(q, np.float32)
    out = []
    for i in range(4):
        a, b, c = q[i - 1], q[i], q[(i + 1) % 4]
        v1, v2 = a - b, c - b
        cosv = float(np.dot(v1, v2) / (np.linalg.norm(v1) * np.linalg.norm(v2) + 1e-6))
        out.append(math.degrees(math.acos(max(-1.0, min(1.0, cosv)))))
    return out


def is_landscape(q) -> bool:
    s = quad_sides(order_quad(q))
    return (s[0] + s[2]) >= (s[1] + s[3])


def default_quad(w, h, margin=0.08):
    mx, my = w * margin, h * margin
    return np.array([[mx, my], [w - mx, my], [w - mx, h - my], [mx, h - my]], np.float32)


# ---------------------------------------------------------------- detección
def _auto_canny(gray, sigma=0.33):
    v = float(np.median(gray))
    lo = int(max(5, (1.0 - sigma) * v))
    hi = int(min(255, max(lo + 20, (1.0 + sigma) * v)))
    return cv2.Canny(gray, lo, hi)


def _quad_from_contour(cnt):
    """Aproxima un contorno con 4 lados (sirve aunque las esquinas sean redondeadas)."""
    hull = cv2.convexHull(cnt)
    peri = cv2.arcLength(hull, True)
    if peri < 40:
        return None
    for eps in (0.01, 0.015, 0.02, 0.03, 0.04, 0.05, 0.07, 0.09):
        ap = cv2.approxPolyDP(hull, eps * peri, True)
        if len(ap) == 4:
            return order_quad(ap.reshape(4, 2))
        if len(ap) < 4:
            break
    # último recurso: rectángulo mínimo que lo contiene
    box = cv2.boxPoints(cv2.minAreaRect(hull))
    return order_quad(box)


def _maps(small):
    """Mapas que usa el puntaje: gradiente (x, y) y una versión suavizada en color Lab."""
    gray = cv2.cvtColor(small, cv2.COLOR_RGB2GRAY)
    g = cv2.GaussianBlur(gray, (3, 3), 0).astype(np.float32)
    gx = cv2.Sobel(g, cv2.CV_32F, 1, 0, ksize=3)
    gy = cv2.Sobel(g, cv2.CV_32F, 0, 1, ksize=3)
    lab = cv2.GaussianBlur(cv2.cvtColor(small, cv2.COLOR_RGB2LAB), (5, 5), 0).astype(np.float32)
    mag = cv2.magnitude(gx, gy)
    thr = max(10.0, float(np.percentile(mag, 92)) * 0.45)
    # modelo de colores del fondo, aprendido de una franja junto al borde de la foto
    h, w = gray.shape
    m = max(4, int(0.035 * min(h, w)))
    strip = np.concatenate([lab[:m].reshape(-1, 3), lab[-m:].reshape(-1, 3),
                            lab[:, :m].reshape(-1, 3), lab[:, -m:].reshape(-1, 3)])
    idx = np.random.default_rng(0).choice(len(strip), min(4000, len(strip)), replace=False)
    data = strip[idx].astype(np.float32)
    k = 5
    crit = (cv2.TERM_CRITERIA_EPS + cv2.TERM_CRITERIA_MAX_ITER, 20, 0.5)
    _, labels, centers = cv2.kmeans(data, k, None, crit, 2, cv2.KMEANS_PP_CENTERS)
    dist = np.min(np.linalg.norm(data[:, None, :] - centers[None], axis=2), axis=1)
    tau = float(np.clip(np.percentile(dist, 80) * 2.0, 7.0, 22.0))
    bgdist = np.min(np.linalg.norm(lab[:, :, None, :] - centers[None, None], axis=3), axis=2)
    return {"gx": gx, "gy": gy, "lab": lab, "thr": thr, "gray": gray, "bgdist": bgdist, "tau": tau}


def _sample(img, xs, ys):
    h, w = img.shape[:2]
    xi = np.clip(np.rint(xs).astype(np.int32), 0, w - 1)
    yi = np.clip(np.rint(ys).astype(np.int32), 0, h - 1)
    return img[yi, xi]


def _score_quads(Q, maps, kind):
    """Puntaje de muchos cuadriláteros a la vez (N, 4, 2). Más alto = más probable.

    Mira cuatro cosas: que cada lado caiga sobre un borde real de la foto, que haya diferencia
    de color entre dentro y fuera (una raya del cuaderno no la tiene), la proporción (DNI 1,586;
    hoja A4 1,414) y el tamaño.
    """
    Q = np.asarray(Q, np.float32)
    N = len(Q)
    if N == 0:
        return np.zeros(0, np.float32)
    gx, gy, lab, thr = maps["gx"], maps["gy"], maps["lab"], maps["thr"]
    h, w = gx.shape
    A = Q
    B = np.roll(Q, -1, axis=1)
    d = B - A
    L = np.linalg.norm(d, axis=2) + 1e-6                     # N,4
    u = d / L[..., None]
    nrm = np.stack([-u[..., 1], u[..., 0]], axis=-1)         # N,4,2
    cen = Q.mean(axis=1)                                     # N,2
    mid = (A + B) / 2
    sgn = np.sign(((cen[:, None, :] - mid) * nrm).sum(-1, keepdims=True))
    sgn[sgn == 0] = 1
    nin = nrm * sgn                                          # normal hacia adentro
    ts = np.linspace(0.08, 0.92, 28, dtype=np.float32)
    P = A[:, :, None, :] + d[:, :, None, :] * ts[None, None, :, None]       # N,4,T,2
    # 1) apoyo en bordes: gradiente proyectado sobre la normal, mejor de ±2 px
    best = np.zeros(P.shape[:3], np.float32)
    for off in (-2, -1, 0, 1, 2):
        pp = P + nin[:, :, None, :] * off
        g = np.abs(_sample(gx, pp[..., 0], pp[..., 1]) * nin[:, :, None, 0]
                   + _sample(gy, pp[..., 0], pp[..., 1]) * nin[:, :, None, 1])
        best = np.maximum(best, g)
    support = (best >= thr).mean(axis=2)                     # N,4
    # 2) contraste dentro/fuera (en Lab, mediana a lo largo del lado)
    off = max(3.0, 0.006 * max(h, w))
    pin = P + nin[:, :, None, :] * off
    pout = P - nin[:, :, None, :] * off
    cin = _sample(lab, pin[..., 0], pin[..., 1])
    cout = _sample(lab, pout[..., 0], pout[..., 1])
    diff = np.linalg.norm(cin - cout, axis=-1)               # N,4,T
    outside = (pout[..., 0] < 0) | (pout[..., 0] > w - 1) | (pout[..., 1] < 0) | (pout[..., 1] > h - 1)
    contrast = np.clip(np.median(diff, axis=2) / 22.0, 0, 1)
    # lados pegados al borde de la foto (documento cortado por el encuadre): valor neutro
    on_border = outside.mean(axis=2) > 0.5
    support = np.where(on_border, 0.55, support)
    contrast = np.where(on_border, 0.55, contrast)
    # 2b) franjas anchas: dentro del documento vs fondo de afuera. Una línea interna (renglón,
    # tabla, cuadros de la tela) tiene lo mismo a ambos lados; el borde real no.
    band = max(6.0, 0.035 * min(h, w))
    bin_ = _sample(lab, (P + nin[:, :, None, :] * band)[..., 0], (P + nin[:, :, None, :] * band)[..., 1])
    pb = P - nin[:, :, None, :] * band
    bout = _sample(lab, pb[..., 0], pb[..., 1])
    bdiff = np.linalg.norm(bin_.mean(axis=2) - bout.mean(axis=2), axis=-1)       # N,4
    bout_out = (pb[..., 0] < 0) | (pb[..., 0] > w - 1) | (pb[..., 1] < 0) | (pb[..., 1] > h - 1)
    bscore = np.clip(bdiff / 18.0, 0, 1)
    bscore = np.where(on_border | (bout_out.mean(axis=2) > 0.5), 0.55, bscore)
    esup = 0.65 * support.mean(axis=1) + 0.35 * support.min(axis=1)
    ecol = 0.5 * (0.65 * contrast.mean(axis=1) + 0.35 * contrast.min(axis=1)) + \
        0.5 * (0.6 * bscore.mean(axis=1) + 0.4 * bscore.min(axis=1))
    # 2c) afuera debe verse fondo (colores del borde de la foto) y adentro no
    bgd, tau = maps["bgdist"], maps["tau"]
    out_bg = (_sample(bgd, pb[..., 0], pb[..., 1]) < tau).mean(axis=2)
    pi2 = P + nin[:, :, None, :] * band
    in_fg = (_sample(bgd, pi2[..., 0], pi2[..., 1]) >= tau).mean(axis=2)
    # si afuera NO hay fondo, ese lado está cortando el documento (p. ej. media hoja): vale 0
    bgfit = np.where(on_border | (bout_out.mean(axis=2) > 0.5), 0.5, out_bg * (0.4 + 0.6 * in_fg))
    ebg = 0.4 * bgfit.mean(axis=1) + 0.6 * bgfit.min(axis=1)
    # 3) proporción y 4) área
    s0, s1, s2, s3 = L[:, 0], L[:, 1], L[:, 2], L[:, 3]
    a_, b_ = (s0 + s2) / 2, (s1 + s3) / 2
    ratio = np.maximum(a_, b_) / np.maximum(np.minimum(a_, b_), 1)
    if kind == "card":
        rscore = np.exp(-((ratio - CARD_RATIO) / 0.2) ** 2)
    else:
        rscore = 0.35 + 0.65 * np.exp(-((ratio - 297 / 210) / 0.3) ** 2)
    x, y = Q[..., 0], Q[..., 1]
    area = 0.5 * np.abs((x * np.roll(y, -1, 1) - np.roll(x, -1, 1) * y).sum(1)) / (w * h)
    ascore = np.sqrt(np.minimum(1.0, area / (0.35 if kind == "card" else 0.6)))
    score = 0.22 * esup + 0.23 * ecol + 0.25 * ebg + 0.15 * rscore + 0.15 * ascore
    # descartes: muy chico, toda la foto, ángulos raros, no convexo
    ok = (area > (0.035 if kind == "card" else 0.1)) & (area < 0.995)
    for i in range(4):
        v1 = A[:, i - 1] - A[:, i]
        v2 = B[:, i] - A[:, i]
        cosv = (v1 * v2).sum(-1) / (np.linalg.norm(v1, axis=-1) * np.linalg.norm(v2, axis=-1) + 1e-6)
        ok &= np.abs(cosv) < 0.64                            # entre ~50° y ~130°
    dn = np.roll(d, -1, 1)
    cross = d[:, :, 0] * dn[:, :, 1] - d[:, :, 1] * dn[:, :, 0]
    ok &= (np.all(cross > 0, axis=1) | np.all(cross < 0, axis=1))
    return np.where(ok, score, -1.0).astype(np.float32)


def _line_quads(small, kind):
    """Cuadriláteros formados por las rectas largas de la foto (bordes del documento)."""
    h, w = small.shape[:2]
    gray = cv2.cvtColor(small, cv2.COLOR_RGB2GRAY)
    g = cv2.GaussianBlur(gray, (5, 5), 0)
    segs = []
    for sig in (0.33, 0.7):
        e = _auto_canny(g, sig)
        ls = cv2.HoughLinesP(e, 1, np.pi / 180, threshold=50, minLineLength=int(0.1 * min(w, h)),
                             maxLineGap=int(0.015 * max(w, h)) + 4)
        if ls is not None:
            segs.extend(ls.reshape(-1, 4).tolist())
    lines = []  # [theta (0..pi), rho, largo]
    for x1, y1, x2, y2 in segs:
        th = math.atan2(y2 - y1, x2 - x1) % math.pi
        nth = th + math.pi / 2
        rho = x1 * math.cos(nth) + y1 * math.sin(nth)
        ln = math.hypot(x2 - x1, y2 - y1)
        for k, (t0, r0, l0) in enumerate(lines):
            dt = abs(th - t0)
            if dt < math.radians(3) and abs(rho - r0) < 8:
                lines[k] = (t0, r0, l0 + ln)
                break
        else:
            lines.append((th, rho, ln))
    lines.sort(key=lambda t: -t[2])
    lines = lines[:22]
    # bordes de la foto como rectas posibles (documento cortado por el encuadre)
    lines += [(0.0, 0.0, 0), (0.0, -float(h - 1), 0), (math.pi / 2, 0.0, 0), (math.pi / 2, float(w - 1), 0)]

    def to_vec(t):
        th, rho, _ = t
        nth = th + math.pi / 2
        p0 = np.array([math.cos(nth), math.sin(nth)], np.float32) * rho
        return np.array([math.cos(th), math.sin(th), p0[0], p0[1]], np.float32)

    vecs = [to_vec(t) for t in lines]
    m = min(w, h)
    pairs = []
    for i in range(len(lines)):
        for j in range(i + 1, len(lines)):
            dt = abs(lines[i][0] - lines[j][0])
            dt = min(dt, math.pi - dt)
            if dt > math.radians(22):
                continue
            nj = np.array([-vecs[j][1], vecs[j][0]], np.float32)
            if abs(float((vecs[i][2:] - vecs[j][2:]) @ nj)) < 0.08 * m:
                continue
            pairs.append((i, j))
    quads = []
    for a in range(len(pairs)):
        i, j = pairs[a]
        for b in range(a + 1, len(pairs)):
            k, l = pairs[b]
            if len({i, j, k, l}) < 4:
                continue
            dt = abs(lines[i][0] - lines[k][0])
            dt = min(dt, math.pi - dt)
            if dt < math.radians(55):
                continue
            pts = [_intersect(vecs[i], vecs[k]), _intersect(vecs[k], vecs[j]),
                   _intersect(vecs[j], vecs[l]), _intersect(vecs[l], vecs[i])]
            if any(p is None for p in pts):
                continue
            q = np.array(pts, np.float32)
            if (q[:, 0] < -0.02 * w).any() or (q[:, 0] > 1.02 * w).any() or \
               (q[:, 1] < -0.02 * h).any() or (q[:, 1] > 1.02 * h).any():
                continue
            quads.append(order_quad(q))
            if len(quads) > 6000:
                return quads
    return quads


def _candidates(small, kind):
    """Varios métodos para proponer cuadriláteros; luego se elige el mejor por puntaje."""
    h, w = small.shape[:2]
    lab = cv2.cvtColor(small, cv2.COLOR_RGB2LAB)
    hsv = cv2.cvtColor(small, cv2.COLOR_RGB2HSV)
    gray = cv2.cvtColor(small, cv2.COLOR_RGB2GRAY)
    chans = [gray, lab[..., 0], hsv[..., 1], lab[..., 1], lab[..., 2]]
    k5 = cv2.getStructuringElement(cv2.MORPH_RECT, (5, 5))
    cands = []

    def add_from_mask(mask, min_frac):
        cnts, _ = cv2.findContours(mask, cv2.RETR_LIST, cv2.CHAIN_APPROX_SIMPLE)
        cnts = sorted(cnts, key=cv2.contourArea, reverse=True)[:8]
        for c in cnts:
            if cv2.contourArea(cv2.convexHull(c)) < min_frac * w * h:
                continue
            q = _quad_from_contour(c)
            if q is not None:
                cands.append(q)

    min_frac = 0.04 if kind == "card" else 0.1
    # 0) bordes con umbrales fijos (el método clásico de los escáneres de celular)
    gb = cv2.GaussianBlur(gray, (5, 5), 0)
    for lo, hi in ((30, 120), (50, 150), (75, 200)):
        e = cv2.Canny(gb, lo, hi)
        e = cv2.dilate(cv2.morphologyEx(e, cv2.MORPH_CLOSE, k5), np.ones((3, 3), np.uint8))
        cnts, _ = cv2.findContours(e, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
        for c in sorted(cnts, key=cv2.contourArea, reverse=True)[:6]:
            if cv2.contourArea(c) >= min_frac * w * h:
                q = _quad_from_contour(c)
                if q is not None:
                    cands.append(q)
    for ch in chans:
        # 1) bordes
        b = cv2.bilateralFilter(ch, 7, 40, 7)
        for sig in (0.33, 0.6):
            e = _auto_canny(b, sig)
            e = cv2.morphologyEx(e, cv2.MORPH_CLOSE, k5, iterations=2)
            add_from_mask(e, min_frac)
        # 2) umbral (objeto más claro u oscuro que el fondo)
        bl = cv2.GaussianBlur(ch, (7, 7), 0)
        _, t = cv2.threshold(bl, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
        for m in (t, 255 - t):
            m = cv2.morphologyEx(m, cv2.MORPH_OPEN, k5, iterations=2)
            m = cv2.morphologyEx(m, cv2.MORPH_CLOSE, k5, iterations=3)
            cnts, _ = cv2.findContours(m, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
            for c in sorted(cnts, key=cv2.contourArea, reverse=True)[:3]:
                if cv2.contourArea(c) >= min_frac * w * h:
                    q = _quad_from_contour(c)
                    if q is not None:
                        cands.append(q)
    # 3) segmentación GrabCut a partir del centro (fondos con textura: tela, cuaderno)
    try:
        g = cv2.resize(small, (w // 2, h // 2), interpolation=cv2.INTER_AREA)
        gm = np.zeros(g.shape[:2], np.uint8)
        gh, gw = gm.shape
        rect = (int(gw * 0.06), int(gh * 0.06), int(gw * 0.88), int(gh * 0.88))
        bgd, fgd = np.zeros((1, 65), np.float64), np.zeros((1, 65), np.float64)
        cv2.grabCut(cv2.cvtColor(g, cv2.COLOR_RGB2BGR), gm, rect, bgd, fgd, 4, cv2.GC_INIT_WITH_RECT)
        fg = np.where((gm == cv2.GC_FGD) | (gm == cv2.GC_PR_FGD), 255, 0).astype(np.uint8)
        fg = cv2.morphologyEx(fg, cv2.MORPH_OPEN, k5, iterations=1)
        cnts, _ = cv2.findContours(fg, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
        if cnts:
            c = max(cnts, key=cv2.contourArea)
            if cv2.contourArea(c) >= min_frac * gw * gh:
                q = _quad_from_contour(c)
                if q is not None:
                    cands.append(q * 2.0)
    except Exception:
        pass
    return cands


def _refine(q, gray):
    """Ajusta cada lado a la línea de borde real más cercana y recalcula las esquinas.

    En tarjetas con esquinas redondeadas, las esquinas quedan en el cruce de los lados
    (como si fueran rectas), que es lo que se necesita para enderezar bien.
    """
    h, w = gray.shape
    gx = cv2.Sobel(gray, cv2.CV_32F, 1, 0, ksize=3)
    gy = cv2.Sobel(gray, cv2.CV_32F, 0, 1, ksize=3)
    mag = cv2.magnitude(gx, gy)
    lines = []
    for i in range(4):
        a, b = q[i].astype(np.float32), q[(i + 1) % 4].astype(np.float32)
        L = float(np.linalg.norm(b - a))
        d = (b - a) / (L + 1e-6)
        nrm = np.array([-d[1], d[0]], np.float32)
        pts = []
        band = max(4, int(0.025 * max(w, h)))
        for t in np.linspace(0.12, 0.88, max(16, int(L / 4))):
            p = a + (b - a) * t
            best, bp = 0.0, None
            for off in range(-band, band + 1):
                x, y = p + nrm * off
                xi, yi = int(round(x)), int(round(y))
                if 0 <= xi < w and 0 <= yi < h:
                    # solo bordes perpendiculares a la normal del lado
                    proj = abs(gx[yi, xi] * nrm[0] + gy[yi, xi] * nrm[1])
                    if proj > best:
                        best, bp = proj, (x, y)
            if bp is not None and best > 15:
                pts.append(bp)
        if len(pts) >= 8:
            line = cv2.fitLine(np.array(pts, np.float32), cv2.DIST_HUBER, 0, 0.01, 0.01).reshape(-1)
            lines.append(line)
        else:
            lines.append(np.array([d[0], d[1], a[0], a[1]], np.float32))
    out = []
    for i in range(4):
        l1, l2 = lines[i - 1], lines[i]
        p = _intersect(l1, l2)
        out.append(p if p is not None else q[i])
    out = np.array(out, np.float32)
    # si el ajuste se fue lejos, se mantiene el original
    if np.max(np.linalg.norm(out - q, axis=1)) > 0.08 * max(w, h):
        return q
    return out


def _intersect(l1, l2):
    vx1, vy1, x1, y1 = l1
    vx2, vy2, x2, y2 = l2
    den = vx1 * vy2 - vy1 * vx2
    if abs(den) < 1e-6:
        return None
    t = ((x2 - x1) * vy2 - (y2 - y1) * vx2) / den
    return np.array([x1 + vx1 * t, y1 + vy1 * t], np.float32)


def _line_of(a, b):
    d = (b - a) / (np.linalg.norm(b - a) + 1e-6)
    return np.array([d[0], d[1], a[0], a[1]], np.float32)


def _adjust_sides(q, maps, kind, rounds=3):
    """Búsqueda local: mueve y gira cada lado (uno a la vez) y se queda con el mejor puntaje.

    Corrige los casos típicos: tarjetas con una franja de color en un borde (la detección se
    queda en el cambio de color interior), o un lado pegado a una raya del cuaderno.
    """
    q = order_quad(q).astype(np.float32)
    h, w = maps["gray"].shape
    lo_x, hi_x, lo_y, hi_y = -0.03 * w, 1.03 * w, -0.03 * h, 1.03 * h
    cur = float(_score_quads(q[None], maps, kind)[0])
    for rnd in range(rounds + 1):
        fine = rnd == rounds
        improved = False
        for i in range(4):
            a, b = q[i], q[(i + 1) % 4]
            prev_l = _line_of(q[i - 1], q[i])
            next_l = _line_of(q[(i + 1) % 4], q[(i + 2) % 4])
            mid = (a + b) / 2
            d0 = (b - a) / (np.linalg.norm(b - a) + 1e-6)
            n0 = np.array([-d0[1], d0[0]], np.float32)
            if np.dot(q.mean(axis=0) - mid, n0) > 0:
                n0 = -n0                                # n0 apunta hacia afuera
            opp_mid = (q[(i + 2) % 4] + q[(i + 3) % 4]) / 2
            depth = abs(float(np.dot(mid - opp_mid, n0)))
            length = float(np.linalg.norm(b - a))
            if fine:
                offs = np.linspace(-0.03 * depth, 0.03 * depth, 13)
                rots = np.radians([-1.5, -0.75, 0, 0.75, 1.5])
            else:
                reach = max(0.3 * depth, 0.75 * length) if kind == "card" else 0.3 * depth
                offs = np.concatenate([np.linspace(-0.15 * depth, 0, 7), np.linspace(0, reach, 30)[1:]])
                rots = np.radians([-6, -3, 0, 3, 6])
            quads = []
            for rot in rots:
                c, s_ = math.cos(rot), math.sin(rot)
                d = np.array([d0[0] * c - d0[1] * s_, d0[0] * s_ + d0[1] * c], np.float32)
                for off in offs:
                    p0 = mid + n0 * off
                    line = np.array([d[0], d[1], p0[0], p0[1]], np.float32)
                    p1 = _intersect(prev_l, line)
                    p2 = _intersect(line, next_l)
                    if p1 is None or p2 is None:
                        continue
                    if not (lo_x <= p1[0] <= hi_x and lo_x <= p2[0] <= hi_x and lo_y <= p1[1] <= hi_y
                            and lo_y <= p2[1] <= hi_y):
                        continue
                    nq = q.copy()
                    nq[i], nq[(i + 1) % 4] = p1, p2
                    quads.append(nq)
            if not quads:
                continue
            Q = np.array(quads, np.float32)
            sc = _score_quads(Q, maps, kind)
            j = int(np.argmax(sc))
            if sc[j] > cur + 1e-4:
                q, cur = order_quad(Q[j]), float(sc[j])
                improved = True
        if not improved and not fine:
            # sin cambios en esta vuelta: pasar directo al ajuste fino
            pass
    return q


def find_quad(rgb: np.ndarray, kind: str = "card"):
    """Busca la tarjeta ("card") o la hoja ("page") en la foto.

    Devuelve (esquinas en píxeles de la foto, confianza 0–1). Con confianza baja (< 0.45) conviene
    pedir al usuario que ajuste las esquinas a mano.
    """
    h, w = rgb.shape[:2]
    f = min(1.0, WORK / max(h, w))
    small = cv2.resize(rgb, (int(w * f), int(h * f)), interpolation=cv2.INTER_AREA) if f < 1 else rgb.copy()
    sh, sw = small.shape[:2]
    maps = _maps(small)
    cands = [order_quad(q) for q in _candidates(small, kind)]
    if USE_LINES:
        cands += _line_quads(small, kind)
    if not cands:
        return default_quad(w, h), 0.0
    Q = np.array(cands, np.float32)
    sc = _score_quads(Q, maps, kind)
    best, best_s = None, -1.0
    for i in np.argsort(-sc)[:6]:
        if sc[i] <= 0:
            break
        adj = _adjust_sides(Q[i], maps, kind)
        s_adj = float(_score_quads(adj[None], maps, kind)[0])
        r = order_quad(_refine(adj, maps["gray"]))
        r[:, 0] = np.clip(r[:, 0], 0, sw - 1)
        r[:, 1] = np.clip(r[:, 1], 0, sh - 1)
        s2 = float(_score_quads(r[None], maps, kind)[0])
        if s2 < s_adj:
            r, s2 = adj, s_adj
        if s2 > best_s:
            best, best_s = r, s2
    if best is None:
        return default_quad(w, h), 0.0
    conf = float(max(0.0, min(1.0, (best_s - 0.4) / 0.4)))
    return order_quad(best / f), conf


# ---------------------------------------------------------------- enderezar
def output_size(quad, kind="card", long_px=None):
    """Tamaño (ancho, alto) del recorte enderezado."""
    q = order_quad(quad)
    s = quad_sides(q)
    wq, hq = (s[0] + s[2]) / 2, (s[1] + s[3]) / 2
    if kind == "card":
        long_px = long_px or int(min(2000, max(1000, max(wq, hq))))
        short = int(round(long_px / CARD_RATIO))
        return (long_px, short) if wq >= hq else (short, long_px)
    # hoja: se respeta la proporción medida (o A4 si se parece)
    ratio = max(wq, hq) / max(1.0, min(wq, hq))
    if abs(ratio - 297 / 210) < 0.08:
        ratio = 297 / 210
    long_px = long_px or int(min(3508, max(1600, max(wq, hq) * 1.1)))
    short = int(round(long_px / ratio))
    return (short, long_px) if hq >= wq else (long_px, short)


def warp(rgb, quad, out_w, out_h):
    q = order_quad(quad)
    dst = np.array([[0, 0], [out_w - 1, 0], [out_w - 1, out_h - 1], [0, out_h - 1]], np.float32)
    M = cv2.getPerspectiveTransform(q, dst)
    return cv2.warpPerspective(rgb, M, (out_w, out_h), flags=cv2.INTER_CUBIC, borderMode=cv2.BORDER_REPLICATE)


def shrink_quad(quad, frac):
    """Achica el cuadrilátero hacia su centro (para no dejar una línea del fondo en el borde)."""
    q = order_quad(quad)
    c = q.mean(axis=0)
    return c + (q - c) * (1.0 - frac)


def straighten(rgb, quad, kind="card"):
    """Recorta y endereza; las tarjetas quedan siempre horizontales."""
    w, h = output_size(quad, kind)
    out = warp(rgb, shrink_quad(quad, 0.012 if kind == "card" else 0.004), w, h)
    if kind == "card" and h > w:
        out = cv2.rotate(out, cv2.ROTATE_90_CLOCKWISE)
    return out


def rotate(rgb, quarter_turns):
    k = quarter_turns % 4
    if k == 1:
        return cv2.rotate(rgb, cv2.ROTATE_90_CLOCKWISE)
    if k == 2:
        return cv2.rotate(rgb, cv2.ROTATE_180)
    if k == 3:
        return cv2.rotate(rgb, cv2.ROTATE_90_COUNTERCLOCKWISE)
    return rgb


def round_corners(rgb, radius_frac=0.04):
    """Esquinas redondeadas con fondo blanco (como la tarjeta real)."""
    h, w = rgb.shape[:2]
    r = int(radius_frac * min(w, h) * 1.6)
    if r < 2:
        return rgb
    mask = np.full((h, w), 255, np.uint8)
    for cx, cy in ((r, r), (w - r - 1, r), (r, h - r - 1), (w - r - 1, h - r - 1)):
        x0, x1 = (0, r) if cx < w / 2 else (w - r, w)
        y0, y1 = (0, r) if cy < h / 2 else (h - r, h)
        mask[y0:y1, x0:x1] = 0
        cv2.circle(mask, (cx, cy), r, 255, -1, lineType=cv2.LINE_AA)
    a = mask.astype(np.float32)[..., None] / 255.0
    return (rgb.astype(np.float32) * a + 255.0 * (1 - a)).astype(np.uint8)


# ---------------------------------------------------------------- aclarar
def enhance(rgb, mode="auto", brightness=0, contrast=0):
    """Mejora la imagen.

    mode: "original" (sin cambios), "auto" (aclara fotos oscuras u opacas, corrige el tinte
    amarillo y da contraste; para tarjetas y fotos), "documento" (fondo blanco parejo, quita
    sombras; para hojas), "gris", "bn" (blanco y negro nítido).
    brightness y contrast: -100 a 100, ajuste manual adicional.
    """
    img = rgb.astype(np.float32)
    if mode == "auto":
        img = cv2.bilateralFilter(np.clip(img, 0, 255).astype(np.uint8), 5, 28, 5).astype(np.float32)
        img = _white_balance(img)
        img = _levels(img, 0.5, 99.6)
        img = _gamma_lift(img, target=0.58)
        img = _clahe(img, clip=1.6)
        img = _saturate(img, 1.12)
        img = _sharpen(img, 0.55, 1.1)
    elif mode == "documento":
        img = _flatten_background(img)
        img = _levels(img, 1.5, 99.0)
        img = _saturate(img, 1.15)
    elif mode == "gris":
        img = _flatten_background(img)
        g = cv2.cvtColor(np.clip(img, 0, 255).astype(np.uint8), cv2.COLOR_RGB2GRAY).astype(np.float32)
        g = _levels(np.dstack([g] * 3), 1.0, 99.0)
        img = g
    elif mode == "bn":
        flat = _flatten_background(img)
        g = cv2.cvtColor(np.clip(flat, 0, 255).astype(np.uint8), cv2.COLOR_RGB2GRAY)
        bw = cv2.adaptiveThreshold(g, 255, cv2.ADAPTIVE_THRESH_GAUSSIAN_C, cv2.THRESH_BINARY,
                                   max(15, (min(g.shape) // 40) | 1), 12)
        img = np.dstack([bw] * 3).astype(np.float32)
    if brightness or contrast:
        c = 1.0 + contrast / 100.0
        b = brightness * 1.2
        img = (img - 128.0) * c + 128.0 + b
    return np.clip(img, 0, 255).astype(np.uint8)


def _white_balance(img):
    """Corrige el tinte (luz amarilla de foco, sombra azulada) usando las zonas más claras."""
    lum = img.mean(axis=2)
    thr = np.percentile(lum, 90)
    sel = lum >= thr
    if sel.sum() < 50:
        return img
    ref = img[sel].mean(axis=0)
    gain = ref.mean() / np.maximum(ref, 1.0)
    gain = np.clip(gain, 0.75, 1.35)
    return img * gain


def _levels(img, lo_p, hi_p):
    lum = img.mean(axis=2)
    lo, hi = np.percentile(lum, lo_p), np.percentile(lum, hi_p)
    if hi - lo < 10:
        return img
    return (img - lo) * (255.0 / (hi - lo))


def _gamma_lift(img, target=0.55):
    """Si la imagen quedó oscura, la aclara con una curva suave (sin quemar los blancos)."""
    x = np.clip(img / 255.0, 0, 1)
    m = float(np.median(x.mean(axis=2)))
    if m <= 0.02 or m >= target:
        return img
    g = math.log(target) / math.log(m)
    g = max(0.45, min(1.0, g))
    return (x ** g) * 255.0


def _clahe(img, clip=1.6):
    lab = cv2.cvtColor(np.clip(img, 0, 255).astype(np.uint8), cv2.COLOR_RGB2LAB)
    cl = cv2.createCLAHE(clipLimit=clip, tileGridSize=(8, 8))
    lab[..., 0] = cl.apply(lab[..., 0])
    return cv2.cvtColor(lab, cv2.COLOR_LAB2RGB).astype(np.float32)


def _saturate(img, k):
    hsv = cv2.cvtColor(np.clip(img, 0, 255).astype(np.uint8), cv2.COLOR_RGB2HSV).astype(np.float32)
    hsv[..., 1] = np.clip(hsv[..., 1] * k, 0, 255)
    return cv2.cvtColor(hsv.astype(np.uint8), cv2.COLOR_HSV2RGB).astype(np.float32)


def _sharpen(img, amount=0.6, sigma=1.2):
    blur = cv2.GaussianBlur(img, (0, 0), sigma)
    return img + (img - blur) * amount


def auto_orient_card(rgb):
    """Pone derecha una tarjeta que quedó de cabeza (180°), leyendo su texto con el OCR.

    Devuelve (imagen, giró). Si el OCR no está disponible, la deja como está.
    """
    try:
        from . import ocr
    except Exception:
        return rgb, False
    gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)
    h, w = gray.shape
    f = 1400.0 / max(h, w)
    gray = cv2.resize(gray, (int(w * f), int(h * f)), interpolation=cv2.INTER_CUBIC if f > 1 else cv2.INTER_AREA)
    score = {}
    for q in (0, 2):
        try:
            doc, page = ocr.ocr_gray(ocr.rotate90(gray, q), 300, "spa")
            text = page.get_text()
            doc.close()
        except Exception:
            return rgb, False
        score[q] = _plausible_words(text)
    if score[2] >= score[0] + 3 and score[2] >= score[0] * 1.4:
        return cv2.rotate(rgb, cv2.ROTATE_180), True
    return rgb, False


_WORD_OK = None


def _plausible_words(text):
    """Cuenta palabras que parecen reales (texto derecho); el texto de cabeza da letras sueltas,
    números mezclados con letras y mayúsculas/minúsculas revueltas."""
    import re
    global _WORD_OK
    if _WORD_OK is None:
        _WORD_OK = re.compile(r"(?:[A-ZÁÉÍÓÚÑ]{4,}|[A-ZÁÉÍÓÚÑ]?[a-záéíóúñ]{3,})")
    n = 0
    for tok in text.split():
        tok = tok.strip(".,;:()[]\"'“”¿?¡!-—")
        if _WORD_OK.fullmatch(tok):
            v = sum(ch in "AEIOUÁÉÍÓÚaeiouáéíóú" for ch in tok) / len(tok)
            if 0.25 <= v <= 0.7:
                n += 1
    return n


def _flatten_background(img):
    """Divide por la iluminación del papel: quita sombras y deja el fondo blanco parejo."""
    h, w = img.shape[:2]
    k = max(15, (min(h, w) // 25) | 1)
    small = cv2.resize(img, (max(1, w // 4), max(1, h // 4)), interpolation=cv2.INTER_AREA)
    kk = max(3, (k // 4) | 1)
    bg = cv2.morphologyEx(small, cv2.MORPH_CLOSE, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (kk, kk)))
    bg = cv2.GaussianBlur(bg, (0, 0), kk / 2)
    bg = cv2.resize(bg, (w, h), interpolation=cv2.INTER_LINEAR)
    out = img / np.maximum(bg, 1.0) * 245.0
    return out


# ---------------------------------------------------------------- hoja A4 con tarjetas
def compose_a4(cards, dpi=300, scale=1.0, layout="vertical", top_mm=None, gap_mm=12.0, border=True):
    """Coloca una o dos tarjetas (ya enderezadas) en una hoja A4 blanca.

    scale=1.0 es el tamaño real (8,56 × 5,40 cm). layout: "vertical" (una debajo de otra) u
    "horizontal" (lado a lado, si entran). top_mm=None las centra en la mitad superior de la hoja.
    Devuelve la imagen de la hoja (RGB) y los rectángulos en mm de cada tarjeta.
    """
    pw, ph = int(round(A4_W_MM / 25.4 * dpi)), int(round(A4_H_MM / 25.4 * dpi))
    page = np.full((ph, pw, 3), 255, np.uint8)
    cw, ch = CARD_W_MM * scale, CARD_H_MM * scale
    n = len(cards)
    rects = []
    if layout == "horizontal" and n == 2 and 2 * cw + gap_mm <= A4_W_MM - 16:
        total_w = 2 * cw + gap_mm
        x0 = (A4_W_MM - total_w) / 2
        if top_mm == "center":
            y0 = (A4_H_MM - ch) / 2
        else:
            y0 = top_mm if top_mm is not None else max(15.0, (A4_H_MM / 2 - ch) / 2)
        rects = [(x0, y0, cw, ch), (x0 + cw + gap_mm, y0, cw, ch)]
    else:
        total_h = n * ch + (n - 1) * gap_mm
        x0 = (A4_W_MM - cw) / 2
        if top_mm == "center":
            y0 = (A4_H_MM - total_h) / 2
        elif top_mm is None:
            y0 = max(12.0, (A4_H_MM / 2 - total_h) / 2) if total_h <= A4_H_MM / 2 - 20 else (A4_H_MM - total_h) / 2
        else:
            y0 = top_mm
        rects = [(x0, y0 + i * (ch + gap_mm), cw, ch) for i in range(n)]
    for img, (x, y, w, h) in zip(cards, rects):
        px, py = int(round(x / 25.4 * dpi)), int(round(y / 25.4 * dpi))
        pw_, ph_ = int(round(w / 25.4 * dpi)), int(round(h / 25.4 * dpi))
        im = img if img.shape[1] >= img.shape[0] else cv2.rotate(img, cv2.ROTATE_90_CLOCKWISE)
        im = cv2.resize(im, (pw_, ph_), interpolation=cv2.INTER_AREA)
        im = round_corners(im)
        py2, px2 = min(ph, py + ph_), min(page.shape[1], px + pw_)
        page[py:py2, px:px2] = im[:py2 - py, :px2 - px]
        if border:
            r = int(0.04 * min(pw_, ph_) * 1.6)
            _rounded_rect(page, px, py, pw_, ph_, r, (170, 170, 170), max(1, dpi // 150))
    return page, rects


def _rounded_rect(img, x, y, w, h, r, color, t):
    cv2.line(img, (x + r, y), (x + w - r, y), color, t, cv2.LINE_AA)
    cv2.line(img, (x + r, y + h), (x + w - r, y + h), color, t, cv2.LINE_AA)
    cv2.line(img, (x, y + r), (x, y + h - r), color, t, cv2.LINE_AA)
    cv2.line(img, (x + w, y + r), (x + w, y + h - r), color, t, cv2.LINE_AA)
    cv2.ellipse(img, (x + r, y + r), (r, r), 180, 0, 90, color, t, cv2.LINE_AA)
    cv2.ellipse(img, (x + w - r, y + r), (r, r), 270, 0, 90, color, t, cv2.LINE_AA)
    cv2.ellipse(img, (x + r, y + h - r), (r, r), 90, 0, 90, color, t, cv2.LINE_AA)
    cv2.ellipse(img, (x + w - r, y + h - r), (r, r), 0, 0, 90, color, t, cv2.LINE_AA)
