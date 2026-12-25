package com.tfyre.bambu.view;

import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.ClientCallable;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.html.Div;

/**
 * A picture with a rectangle on it: drag the rectangle to move it, a corner to resize it (or focus a corner and use
 * the arrow keys). Edges are fractions of the picture, 0 to 1, measured from its top left corner.
 * <p>
 * The picture is whatever component is given - a live camera image, or a stream - and never takes the pointer.
 */
class RegionEditor extends Div {

    /** The rectangle, as fractions of the picture. */
    record Region(double left, double top, double right, double bottom) {

        /** A rectangle that is on the picture and not turned inside out, whatever the browser sent. */
        static Region of(final double left, final double top, final double right, final double bottom) {
            final double l = clamp(left, 0, 1 - MIN);
            final double t = clamp(top, 0, 1 - MIN);
            return new Region(l, t, clamp(right, l + MIN, 1), clamp(bottom, t + MIN, 1));
        }

        private static double clamp(final double v, final double min, final double max) {
            return Double.isFinite(v) ? Math.round(Math.max(min, Math.min(max, v)) * 100) / 100d : min;
        }
    }

    interface Listener {

        void changed(Region region);
    }

    /** Smallest side, as a fraction of the picture. */
    static final double MIN = 0.05;

    private final Listener listener;
    private Region region;

    RegionEditor(final Component picture, final Region region, final String label, final Listener listener) {
        this.listener = listener;
        this.region = region;
        addClassName("region-editor");
        final Div pic = new Div(picture);
        pic.addClassName("region-pic");
        final Div box = new Div();
        box.addClassName("region-box");
        for (final String corner : new String[]{"nw", "ne", "sw", "se"}) {
            final Div h = new Div();
            h.addClassNames("region-handle", corner);
            h.getElement().setAttribute("data-c", corner).setAttribute("tabindex", "0").setAttribute("role", "button")
                    .setAttribute("aria-label", "%s: %s corner. Arrow keys move it.".formatted(label, switch (corner) {
                        case "nw" -> "top left";
                        case "ne" -> "top right";
                        case "sw" -> "bottom left";
                        default -> "bottom right";
                    }));
            box.add(h);
        }
        add(pic, box);
    }

    void setRegion(final Region r) {
        region = r;
        getElement().executeJs("if (this.__region) { this.__region($0, $1, $2, $3); }", r.left(), r.top(), r.right(), r.bottom());
    }

    @Override
    protected void onAttach(final AttachEvent attachEvent) {
        super.onAttach(attachEvent);
        getElement().executeJs("""
                const root = this, box = root.querySelector('.region-box'), MIN = 0.05;
                let r = [$0, $1, $2, $3], drag = null, timer = null;
                const draw = () => {
                    box.style.left = r[0] * 100 + '%'; box.style.top = r[1] * 100 + '%';
                    box.style.width = (r[2] - r[0]) * 100 + '%'; box.style.height = (r[3] - r[1]) * 100 + '%';
                };
                // The server redraws every card's rectangle after a change; one being dragged keeps its own.
                root.__region = (l, t, rt, b) => { if (!drag) { r = [l, t, rt, b]; draw(); } };
                draw();
                if (root.__regionWired) { return; }
                root.__regionWired = true;
                const lim = (v, a, b) => Math.max(a, Math.min(b, v));
                const send = () => root.$server.regionChanged(r[0], r[1], r[2], r[3]);
                const move = (from, corner, dx, dy) => {
                    if (!corner) {
                        dx = lim(dx, -from[0], 1 - from[2]); dy = lim(dy, -from[1], 1 - from[3]);
                        return [from[0] + dx, from[1] + dy, from[2] + dx, from[3] + dy];
                    }
                    const n = from.slice();
                    if (corner.includes('w')) { n[0] = lim(from[0] + dx, 0, from[2] - MIN); }
                    if (corner.includes('e')) { n[2] = lim(from[2] + dx, from[0] + MIN, 1); }
                    if (corner.includes('n')) { n[1] = lim(from[1] + dy, 0, from[3] - MIN); }
                    if (corner.includes('s')) { n[3] = lim(from[3] + dy, from[1] + MIN, 1); }
                    return n;
                };
                box.addEventListener('pointerdown', e => {
                    e.preventDefault();
                    drag = { x: e.clientX, y: e.clientY, from: r.slice(), corner: e.target.dataset.c || '' };
                    box.setPointerCapture(e.pointerId);
                });
                box.addEventListener('pointermove', e => {
                    if (!drag) { return; }
                    const s = root.getBoundingClientRect();
                    r = move(drag.from, drag.corner, (e.clientX - drag.x) / s.width, (e.clientY - drag.y) / s.height);
                    draw();
                });
                const end = () => {
                    if (!drag) { return; }
                    const moved = drag.from.some((v, i) => v !== r[i]);
                    drag = null;
                    if (moved) { send(); }
                };
                box.addEventListener('pointerup', end);
                box.addEventListener('pointercancel', end);
                box.addEventListener('keydown', e => {
                    const d = { ArrowLeft: [-.01, 0], ArrowRight: [.01, 0], ArrowUp: [0, -.01], ArrowDown: [0, .01] }[e.key];
                    if (!d || !e.target.dataset.c) { return; }
                    e.preventDefault();
                    r = move(r, e.target.dataset.c, d[0], d[1]);
                    draw();
                    clearTimeout(timer);
                    timer = setTimeout(send, 500);
                });
                """, region.left(), region.top(), region.right(), region.bottom());
    }

    @ClientCallable
    private void regionChanged(final double left, final double top, final double right, final double bottom) {
        region = Region.of(left, top, right, bottom);
        listener.changed(region);
    }
}
