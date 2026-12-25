package com.tfyre.bambu.view;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.router.RouterLink;
import com.vaadin.flow.server.VaadinRequest;
import jakarta.annotation.security.RolesAllowed;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The strip across the top of pages that share one menu entry, so they read as one page with tabs. Each tab is still
 * its own route: every old link and bookmark keeps working. The menu is built from the same lists (see MainLayout),
 * so a page can't be in a strip and missing from its menu entry.
 */
public enum PageTabs {

    PRINT(tabs("Library", FilesView.class, "SD cards", SdCardView.class)),
    LISTINGS(tabs("Print files", MappingsView.class, "Thumbnails", ThumbnailsView.class)),
    STOCK(tabs("On hand", InventoryView.class, "Shelf planner", ShelfView.class, "Spools", SpoolsView.class)),
    REPORTS(tabs("Profit", ProfitView.class, "Print history", HistoryView.class)),
    SETTINGS(tabs("App settings", AppSettingsView.class, "Printers", PrinterSettingsView.class,
            "Alerts", NotificationSettingsView.class, "Alert log", NotificationsView.class,
            "Etsy", EtsyOrdersView.class, "eBay", EbayOrdersView.class,
            "Certificate", CertificateView.class, "Printer connections", PrinterConnectionsView.class, "Smart plugs", TasmotaSettingsView.class,
            "Printer messages", LogsView.class));

    private final Map<String, Class<? extends Component>> pages;

    PageTabs(final Map<String, Class<? extends Component>> pages) {
        this.pages = pages;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Class<? extends Component>> tabs(final Object... pairs) {
        final Map<String, Class<? extends Component>> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], (Class<? extends Component>) pairs[i + 1]);
        }
        return out;
    }

    public List<Class<? extends Component>> pages() {
        return List.copyOf(pages.values());
    }

    /** The strip, with only the tabs this user may open. Nothing at all when that leaves one. */
    public Component create() {
        final Div strip = new Div();
        strip.addClassName("page-tabs");
        pages.forEach((label, page) -> {
            if (allowed(page)) {
                strip.add(new RouterLink(label, page));
            }
        });
        strip.setVisible(strip.getComponentCount() > 1);
        return strip;
    }

    public static boolean allowed(final Class<? extends Component> page) {
        final VaadinRequest request = VaadinRequest.getCurrent();
        final RolesAllowed roles = page.getAnnotation(RolesAllowed.class);
        return roles == null || request == null || Arrays.stream(roles.value()).anyMatch(request::isUserInRole);
    }
}
