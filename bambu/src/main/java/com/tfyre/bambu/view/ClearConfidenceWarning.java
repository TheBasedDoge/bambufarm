package com.tfyre.bambu.view;

import com.tfyre.bambu.ClearConfidenceConverter;
import com.tfyre.bambu.printer.BedDiffService;
import com.tfyre.bambu.printer.BedPhotoBank;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import java.util.Optional;

/** The red box for a bed check set looser than is safe. It has no close button on purpose. */
final class ClearConfidenceWarning extends Div {

    ClearConfidenceWarning(final String text) {
        addClassName("danger-note");
        getElement().setAttribute("role", "alert");
        add(new Icon(VaadinIcon.WARNING), new Span(text));
    }

    static Optional<ClearConfidenceWarning> of(final Optional<String> value) {
        return value.filter(ClearConfidenceWarning::isLow).map(v -> new ClearConfidenceWarning(
                ("The bed check accepts a clear bed at %s%% confidence, so a print could start on top of a part. "
                + "%d%% is the safe setting: App settings, AI checks, How sure a clear bed must be.").formatted(v, ClearConfidenceConverter.SAFE)));
    }

    /** The same for empty-bed photos that match too easily: no occupied bed has read below 3.3, no empty one needs above 2.7. */
    static Optional<ClearConfidenceWarning> ofPhotoMatch(final BedDiffService settings) {
        return settings.isPhotoBank() && settings.getPhotoMatch() > BedPhotoBank.MATCH ? Optional.of(new ClearConfidenceWarning(
                ("A bed counts as matching an empty photo up to %.1f, so a print could start on top of a part. "
                + "%.1f is the safe setting: AI checks, Safety, Advanced, Photo match limit.").formatted(settings.getPhotoMatch(), BedPhotoBank.MATCH)))
                : Optional.empty();
    }

    /** Also for a ${...} reference, since what that stands for isn't known here. */
    static boolean isLow(final String value) {
        final String v = value.strip();
        return v.contains("${") || v.matches("[0-9]{1,3}") && Integer.parseInt(v) < ClearConfidenceConverter.SAFE;
    }
}
