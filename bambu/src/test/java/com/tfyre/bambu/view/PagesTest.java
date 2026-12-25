package com.tfyre.bambu.view;

import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PagesTest {

    @Test
    void aRegionStaysOnThePictureWhateverTheBrowserSends() {
        assertEquals(new RegionEditor.Region(0.1, 0.2, 0.8, 0.9), RegionEditor.Region.of(0.1, 0.2, 0.8, 0.9));
        for (final double[] v : new double[][]{{-3, -3, 9, 9}, {0.9, 0.9, 0.1, 0.1}, {1, 1, 1, 1},
            {Double.NaN, Double.POSITIVE_INFINITY, Double.NaN, Double.NEGATIVE_INFINITY}}) {
            final RegionEditor.Region r = RegionEditor.Region.of(v[0], v[1], v[2], v[3]);
            assertTrue(r.left() >= 0 && r.top() >= 0 && r.right() <= 1 && r.bottom() <= 1, r.toString());
            assertTrue(r.right() - r.left() > 0.04 && r.bottom() - r.top() > 0.04, r.toString());
        }
    }

    @Test
    void saysHowOldAPhotoIs() {
        assertEquals("just now", BedPhotosPanel.age(Duration.ofSeconds(-5)));
        assertEquals("12 min ago", BedPhotosPanel.age(Duration.ofMinutes(12)));
        assertEquals("3h ago", BedPhotosPanel.age(Duration.ofMinutes(200)));
        assertEquals("1 day ago", BedPhotosPanel.age(Duration.ofHours(30)));
        assertEquals("no checks yet", BedPhotosPanel.changed(List.of()));
    }

    /** An alert in two groups would have two switches for one setting; a typo would hide it under Other. */
    @Test
    void everyAlertIsInExactlyOneGroup() {
        final List<String> grouped = NotificationSettingsView.GROUPS.values().stream().flatMap(List::stream).sorted().toList();
        final List<String> known = NotificationSettingsView.EVENTS.stream().map(NotificationSettingsView.EventDef::id)
                .sorted().collect(Collectors.toList());
        assertEquals(known, grouped);
    }
}
