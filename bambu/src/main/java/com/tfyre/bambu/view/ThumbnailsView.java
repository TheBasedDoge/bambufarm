package com.tfyre.bambu.view;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.SystemRoles;
import com.tfyre.bambu.YesNoCancelDialog;
import com.tfyre.bambu.printer.EtsyStudioStore;
import com.tfyre.bambu.printer.MarketListingCache;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.combobox.MultiSelectComboBox;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.IFrame;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.router.BeforeEnterEvent;
import com.vaadin.flow.router.BeforeEnterObserver;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.QueryParameters;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.server.StreamResource;
import jakarta.annotation.security.RolesAllowed;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Thumbnail Generator, the listing thumbnail and banner maker, as a farm tab.
 * <p>
 * The app is one self-contained HTML file ({@code resources/etsystudio/thumbnail_creator.html}, the same file the
 * stand-alone copy and its MCP server use) and runs entirely in the browser. It is deliberately NOT in
 * {@code META-INF/resources}, which Quarkus serves to anyone: it is handed out through this admin-only view's
 * session-bound resource URL instead, and shown in a frame. That URL is on the farm's own origin, so folder export
 * and the eyedropper work as in the stand-alone file.
 * <p>
 * <b>Saved work lives on the farm PC, in projects.</b> The page is served with {@code farm-storage.js} in front of
 * the app's own script: it answers the app's localStorage and IndexedDB calls from the farm ({@link EtsyStudioStore},
 * through {@link com.tfyre.bambu.security.EtsyStudioServlet}). Each project is one of the app's sessions with a name
 * and the listings it is for; the bar above the app opens, creates, renames, links and deletes them, and switching
 * reloads the app on the other project. Presets and text suggestions are shared. The app file itself is unchanged.
 * <p>
 * Deep links: {@code /thumbnails?project=<id>}, and {@code /thumbnails?listing=<market>:<key>} (the Mappings page's
 * Thumbnails button) opens the listing's project, or starts one named after the listing.
 * <p>
 * To update the app: replace the HTML file and rebuild.
 */
@Route(value = "thumbnails", layout = com.tfyre.bambu.MainLayout.class)
@PageTitle("Thumbnails")
@RolesAllowed(SystemRoles.ROLE_ADMIN)
public class ThumbnailsView extends VerticalLayout implements BeforeEnterObserver {

    static final String APP = "/etsystudio/thumbnail_creator.html";
    static final String SHIM = "/etsystudio/farm-storage.js";

    private final EtsyStudioStore store;
    private final ObjectMapper mapper;
    private final MarketListingCache listings;

    private final ComboBox<EtsyStudioStore.Project> picker = new ComboBox<>();
    private final Div linked = new Div();
    private final IFrame frame = new IFrame();
    private String current;

    public ThumbnailsView(final EtsyStudioStore store, final ObjectMapper mapper, final MarketListingCache listings) {
        this.store = store;
        this.mapper = mapper;
        this.listings = listings;
        setPadding(false);
        setSpacing(false);
        setSizeFull();
        addClassName("thumbnails-view");

        picker.setPlaceholder("Thumbnail project");
        picker.setWidth("380px");
        picker.setItemLabelGenerator(this::label);
        picker.setTooltipText("Each project is one set of photos and edits, linked to the listings it is for");
        picker.addValueChangeListener(e -> {
            if (e.isFromClient() && e.getValue() != null) {
                open(e.getValue().id());
            }
        });
        final Button add = button("New", VaadinIcon.PLUS, () -> editDialog(null));
        add.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        final Button edit = button("Name and listings", VaadinIcon.LINK, () -> project().ifPresent(this::editDialog));
        final Button delete = button("Delete", VaadinIcon.TRASH, this::askDelete);
        delete.addThemeVariants(ButtonVariant.LUMO_ERROR);

        final HorizontalLayout bar = new HorizontalLayout(new Span("Project"), picker, add, edit, delete, linked);
        bar.setAlignItems(FlexComponent.Alignment.CENTER);
        bar.setWidthFull();
        bar.getStyle().set("flex-wrap", "wrap").set("padding", "6px 12px").set("gap", "8px")
                .set("border-bottom", "1px solid var(--lumo-contrast-10pct)");
        linked.getStyle().set("display", "flex").set("flex-wrap", "wrap").set("gap", "6px");

        frame.getElement().setAttribute("title", "Thumbnail Generator");
        frame.getElement().setAttribute("allow", "clipboard-read; clipboard-write");
        frame.getStyle().set("border", "0").set("width", "100%").set("flex", "1 1 auto")
                .set("min-height", "calc(100vh - var(--bambu-header-height, 64px) - 52px)").set("display", "block");
        add(PageTabs.LISTINGS.create(), bar, frame);
        setFlexGrow(1, frame);
    }

    private static Button button(final String text, final VaadinIcon icon, final Runnable action) {
        final Button b = new Button(text, new Icon(icon), e -> action.run());
        b.addThemeVariants(ButtonVariant.LUMO_SMALL);
        return b;
    }

    private String label(final EtsyStudioStore.Project p) {
        final int n = store.imageCount(p.id());
        final int l = p.listings().size();
        return "%s · %d photo%s%s".formatted(p.name(), n, n == 1 ? "" : "s",
                l == 0 ? "" : " · %d listing%s".formatted(l, l == 1 ? "" : "s"));
    }

    // -------------------------------------------------------------------------
    // which project
    // -------------------------------------------------------------------------
    @Override
    public void beforeEnter(final BeforeEnterEvent event) {
        final Map<String, List<String>> q = event.getLocation().getQueryParameters().getParameters();
        final Optional<String> project = first(q, "project").filter(id -> store.project(id).isPresent());
        if (project.isPresent()) {
            open(project.get());
            return;
        }
        // anything else lands on ?project=<id>, so the address can be bookmarked and reloaded
        try {
            final Optional<String> listing = first(q, "listing").filter(l -> l.contains(":"));
            final String id;
            if (listing.isPresent()) {
                final String l = listing.get();
                id = forListing(l.substring(0, l.indexOf(':')), l.substring(l.indexOf(':') + 1));
            } else {
                final List<EtsyStudioStore.Project> all = store.projects();
                id = all.isEmpty() ? store.create("Untitled", List.of()).id() : all.get(0).id();
            }
            event.forwardTo("thumbnails", QueryParameters.simple(Map.of("project", id)));
        } catch (IOException ex) {
            Notification.show("Could not open the thumbnail project: " + ex.getMessage());
        }
    }

    private static Optional<String> first(final Map<String, List<String>> q, final String name) {
        return Optional.ofNullable(q.get(name)).filter(l -> !l.isEmpty()).map(l -> l.get(0)).filter(s -> !s.isBlank());
    }

    /** The listing's project, or a new one named after the listing and linked to it. */
    private String forListing(final String market, final String key) throws IOException {
        final Optional<EtsyStudioStore.Project> existing = store.projectFor(market, key);
        if (existing.isPresent()) {
            return existing.get().id();
        }
        final EtsyStudioStore.Link link = allListings().stream()
                .filter(l -> l.market().equals(market) && l.key().equals(key)).findFirst()
                .orElse(new EtsyStudioStore.Link(market, key, key));
        final EtsyStudioStore.Project p = store.create(shortName(link.title()), List.of(link));
        Notification.show("New thumbnail project for " + link.label());
        return p.id();
    }

    /** A listing title with sizes, colours and everything it fits is a long project name; keep 60. */
    private static String shortName(final String title) {
        final String t = title == null ? "Untitled" : title.strip();
        return t.length() <= 60 ? t : t.substring(0, 57).strip() + "...";
    }

    private Optional<EtsyStudioStore.Project> project() {
        return current == null ? Optional.empty() : store.project(current);
    }

    private void open(final String id) {
        current = id;
        final StreamResource html = new StreamResource("thumbnails.html", () -> page(id));
        html.setContentType("text/html; charset=utf-8");
        html.setCacheTime(0);
        frame.getElement().setAttribute("src", html);
        refreshBar();
        getUI().ifPresent(ui -> ui.getPage().getHistory().replaceState(null,
                new com.vaadin.flow.router.Location("thumbnails", QueryParameters.simple(Map.of("project", id)))));
    }

    private void refreshBar() {
        final List<EtsyStudioStore.Project> all = store.projects();
        picker.setItems(all);
        project().ifPresent(picker::setValue);
        linked.removeAll();
        project().ifPresent(p -> {
            if (p.listings().isEmpty()) {
                final Span none = new Span("Not linked to a listing");
                none.getStyle().setColor("var(--lumo-secondary-text-color)").set("font-size", "var(--lumo-font-size-s)");
                linked.add(none);
            }
            p.listings().forEach(l -> {
                final Span chip = new Span(l.label());
                chip.getElement().getThemeList().add("badge pill");
                chip.getStyle().set("max-width", "320px").set("overflow", "hidden").set("text-overflow", "ellipsis")
                        .set("white-space", "nowrap");
                chip.setTitle(l.label());
                linked.add(chip);
            });
        });
    }

    // -------------------------------------------------------------------------
    // new / edit / delete
    // -------------------------------------------------------------------------

    /** Every listing the farm knows: the active listings on both marketplaces. */
    private List<EtsyStudioStore.Link> allListings() {
        final Map<String, EtsyStudioStore.Link> out = new LinkedHashMap<>();
        listings.getEtsy().forEach(l -> out.put("etsy:" + l.listingId(),
                new EtsyStudioStore.Link("etsy", String.valueOf(l.listingId()), com.tfyre.bambu.printer.HtmlText.plain(l.title()))));
        listings.getEbay().forEach(l -> out.put("ebay:" + l.listingKey(),
                new EtsyStudioStore.Link("ebay", l.listingKey(), l.title())));
        return new ArrayList<>(out.values());
    }

    /** New project ({@code p == null}), or the name and linked listings of an existing one. */
    private void editDialog(final EtsyStudioStore.Project p) {
        final Dialog d = new Dialog();
        d.setHeaderTitle(p == null ? "New thumbnail project" : "Project name and listings");
        final TextField name = new TextField("Name");
        name.setWidthFull();
        name.setValue(p == null ? "" : p.name());
        name.setPlaceholder("e.g. Desk Organizer");
        final MultiSelectComboBox<EtsyStudioStore.Link> pick = new MultiSelectComboBox<>("Listings it makes images for");
        final List<EtsyStudioStore.Link> items = allListings();
        // a linked listing that is no longer active keeps its link
        if (p != null) {
            p.listings().stream().filter(l -> items.stream().noneMatch(i -> i.market().equals(l.market()) && i.key().equals(l.key())))
                    .forEach(items::add);
        }
        pick.setItems(items);
        pick.setItemLabelGenerator(EtsyStudioStore.Link::label);
        pick.setWidthFull();
        pick.setHelperText(items.isEmpty() ? "No listings loaded yet - Refresh listings under Listings" : "Etsy and eBay active listings");
        if (p != null) {
            pick.select(items.stream().filter(i -> p.listings().stream()
                    .anyMatch(l -> l.market().equals(i.market()) && l.key().equals(i.key()))).toList());
        }
        pick.addSelectionListener(e -> {
            if (name.getValue().isBlank() && !e.getValue().isEmpty()) {
                name.setValue(shortName(e.getValue().iterator().next().title()));
            }
        });
        final Button save = new Button(p == null ? "Create" : "Save", e -> {
            try {
                final List<EtsyStudioStore.Link> links = List.copyOf(pick.getSelectedItems());
                if (p == null) {
                    final String n = name.getValue().isBlank() && !links.isEmpty() ? shortName(links.get(0).title()) : name.getValue();
                    open(store.create(n, links).id());
                } else {
                    store.rename(p.id(), name.getValue());
                    store.setListings(p.id(), links);
                    refreshBar();
                }
                d.close();
            } catch (IOException ex) {
                Notification.show("Could not save: " + ex.getMessage());
            }
        });
        save.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        final VerticalLayout body = new VerticalLayout(name, pick);
        body.setPadding(false);
        body.setWidth("560px");
        d.add(body);
        d.getFooter().add(new Button("Cancel", e -> d.close()), save);
        d.open();
        name.focus();
    }

    private void askDelete() {
        project().ifPresent(p -> YesNoCancelDialog.show(("Delete the thumbnail project \"%s\" and its %d photo%s?\n\n"
                + "Its photos, cutouts and edits are removed from the farm PC. Images you already exported are not "
                + "touched.").formatted(p.name(), store.imageCount(p.id()), store.imageCount(p.id()) == 1 ? "" : "s"), ync -> {
                    if (!ync.isConfirmed()) {
                        return;
                    }
                    try {
                        store.delete(p.id());
                        final List<EtsyStudioStore.Project> rest = store.projects();
                        open(rest.isEmpty() ? store.create("Untitled", List.of()).id() : rest.get(0).id());
                        Notification.show("Deleted " + p.name());
                    } catch (IOException ex) {
                        Notification.show("Could not delete: " + ex.getMessage());
                    }
                }));
    }

    // -------------------------------------------------------------------------
    // the page
    // -------------------------------------------------------------------------
    private static String resource(final String name) {
        try (InputStream in = ThumbnailsView.class.getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException("missing " + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    /**
     * The app with the farm storage script in front of it, the open project, and the app's saved small values
     * inlined so its synchronous localStorage reads at start-up already see them. Built per request.
     */
    private InputStream page(final String project) {
        String kv;
        try {
            kv = mapper.writeValueAsString(store.values());
        } catch (JsonProcessingException ex) {
            kv = "{}";
        }
        // inside a <script>: "</" must not appear, or a stored value could close the tag
        kv = kv.replace("</", "<\\/").replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
        final String inject = "<script>window.__ETSY_KV=" + kv + ";window.__ETSY_PROJECT=\"" + project
                + "\";</script>\n<script>\n" + resource(SHIM) + "\n</script>\n";
        final String app = resource(APP);
        final int head = app.indexOf("<head>");
        final String out = head < 0 ? inject + app
                : app.substring(0, head + "<head>".length()) + "\n" + inject + app.substring(head + "<head>".length());
        return new ByteArrayInputStream(out.getBytes(StandardCharsets.UTF_8));
    }
}
