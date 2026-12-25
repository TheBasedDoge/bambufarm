package com.tfyre.bambu.printer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Thin HTTP wrapper around eBay's Sell Fulfillment API (getOrders) for reading open orders.
 * Critical calls (like fetching orders) throw with a descriptive message on failure so it can be surfaced to the
 * user; cosmetic calls swallow failures and return empty, per {@link #get(String)}.
 */
@ApplicationScoped
public class EbayApiClient {

    public record Variation(String propertyName, String value) {
    }

    public record LineItem(
            String lineItemId, String sku, String legacyItemId, String title, int quantity,
            List<Variation> variationAspects, Optional<String> personalization, double lineTotal) {

        /** Stable identity for a listing when mapping to a gcode file: SKU if present, else the item id. */
        public String listingKey() {
            return (sku != null && !sku.isBlank()) ? sku : legacyItemId;
        }
    }

    /**
     * @param buyerNote       what the buyer typed at checkout, or blank
     * @param cancelled       eBay has cancelled the order or refunded it in full
     * @param marketplaceFee  eBay's fee for the whole order as eBay reports it (0 until eBay has assessed it)
     * @param shippingCharged what the buyer paid for delivery
     * @param shipBy          the latest moment eBay counts the first line item as shipped on time
     */
    public record Order(String orderId, String buyerUsername, Instant creationDate, String fulfillmentStatus,
            List<LineItem> lineItems, String buyerNote, boolean cancelled, double marketplaceFee, double shippingCharged,
            Optional<Instant> shipBy) {

        public boolean isShipped() {
            return "FULFILLED".equalsIgnoreCase(fulfillmentStatus);
        }
    }

    @Inject
    BambuConfig config;
    @Inject
    ObjectMapper mapper;
    @Inject
    EbayOAuthService oauth;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private String apiBase() {
        return config.ebay().sandbox() ? "https://api.sandbox.ebay.com" : "https://api.ebay.com";
    }

    /**
     * Performs the GET and throws a descriptive exception on any failure (missing auth, non-2xx, network error)
     * instead of swallowing it - callers that need the failure to surface to the user (e.g. the order poller,
     * whose error message is shown on the Sales Orders page) should use this rather than {@link #get(String)}.
     */
    private JsonNode getOrThrow(final String path) throws Exception {
        final Optional<String> token = oauth.getValidAccessToken();
        if (token.isEmpty()) {
            throw new IllegalStateException("Not connected to eBay, or the connection has expired - reconnect under Settings, eBay.");
        }
        HttpResponse<String> response = send(path, token.get());
        if (response.statusCode() == 401) {
            // The server says the token is dead while our clock says it is not - believe the server, once.
            final Optional<String> fresh = oauth.refreshAfterRejection(token.get());
            if (fresh.isPresent()) {
                Log.infof("EbayApiClient: GET %s -> HTTP 401, token refreshed - retrying once", path);
                response = send(path, fresh.get());
            }
        }
        if (response.statusCode() >= 300) {
            Log.errorf("EbayApiClient: GET %s -> HTTP %d: %s", path, response.statusCode(), response.body());
            throw new IllegalStateException("eBay API returned HTTP %d for %s: %s"
                    .formatted(response.statusCode(), path, truncate(response.body())));
        }
        return mapper.readTree(response.body());
    }

    private HttpResponse<String> send(final String path, final String token) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(path.startsWith("https://") ? path : apiBase() + path))
                .timeout(config.ebay().timeout())
                .header("Authorization", "Bearer " + token)
                .header("X-EBAY-C-MARKETPLACE-ID", config.ebay().marketplaceId())
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String truncate(final String s) {
        return s == null ? "" : (s.length() > 300 ? s.substring(0, 300) + "…" : s);
    }

    // -------------------------------------------------------------------------
    // Active listings - Trading API GetMyeBaySelling
    // -------------------------------------------------------------------------

    /** An active listing, for the Mappings tab. {@link #listingKey()} matches {@link LineItem#listingKey()}. */
    public record EbayListing(String itemId, String sku, String title, int quantity, String imageUrl,
            List<EbayVariation> variations) {

        /** Stable identity for mapping: SKU if present, else the item id - same rule as order line items. */
        public String listingKey() {
            return (sku != null && !sku.isBlank()) ? sku : itemId;
        }
    }

    /**
     * One variation of a multi-variation eBay listing (e.g. Color=Red, Size=Large). Each variation of a listing
     * usually carries its own SKU, which is exactly what an order line item reports, so
     * {@link #listingKey(String)} matches {@link LineItem#listingKey()} for that variation.
     */
    public record EbayVariation(String sku, List<Variation> specifics, int quantityAvailable) {

        /** SKU if the variation has one, else the parent listing's item id - the same rule order line items use. */
        public String listingKey(final String parentItemId) {
            return (sku != null && !sku.isBlank()) ? sku : parentItemId;
        }
    }

    private String tradingApiUrl() {
        return config.ebay().sandbox() ? "https://api.sandbox.ebay.com/ws/api.dll" : "https://api.ebay.com/ws/api.dll";
    }

    /**
     * Fetches ALL active listings via the Trading API's {@code GetMyeBaySelling} (paginated). The modern
     * Inventory API only returns listings created through it, so for shops managed via the eBay website this
     * legacy XML call is the one that actually sees everything. Requires the base + inventory scopes added to
     * the consent flow - accounts connected before that must Disconnect + Connect once on the orders page.
     */
    public List<EbayListing> getActiveListings() throws Exception {
        final Optional<String> token = oauth.getValidAccessToken();
        if (token.isEmpty()) {
            throw new IllegalStateException("Not connected to eBay - connect under Settings, eBay.");
        }
        final List<EbayListing> result = new ArrayList<>();
        int page = 1;
        int totalPages = 1;
        while (page <= totalPages && page <= 10) {
            final String body = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <GetMyeBaySellingRequest xmlns="urn:ebay:apis:eBLBaseComponents">
                      <ActiveList>
                        <Include>true</Include>
                        <Pagination>
                          <EntriesPerPage>200</EntriesPerPage>
                          <PageNumber>%d</PageNumber>
                        </Pagination>
                      </ActiveList>
                      <SoldList><Include>false</Include></SoldList>
                      <UnsoldList><Include>false</Include></UnsoldList>
                      <ScheduledList><Include>false</Include></ScheduledList>
                      <DeletedFromSoldList><Include>false</Include></DeletedFromSoldList>
                      <DeletedFromUnsoldList><Include>false</Include></DeletedFromUnsoldList>
                      <DetailLevel>ReturnAll</DetailLevel>
                    </GetMyeBaySellingRequest>
                    """.formatted(page);
            final HttpRequest request = HttpRequest.newBuilder(URI.create(tradingApiUrl()))
                    .timeout(config.ebay().timeout())
                    .header("X-EBAY-API-COMPATIBILITY-LEVEL", "1193")
                    .header("X-EBAY-API-CALL-NAME", "GetMyeBaySelling")
                    .header("X-EBAY-API-SITEID", "0")
                    .header("X-EBAY-API-IAF-TOKEN", token.get())
                    .header("Content-Type", "text/xml")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            final HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 300) {
                Log.errorf("EbayApiClient: GetMyeBaySelling -> HTTP %d: %s", response.statusCode(), response.body());
                throw new IllegalStateException("eBay Trading API returned HTTP %d: %s"
                        .formatted(response.statusCode(), truncate(response.body())));
            }
            final org.w3c.dom.Document doc = parseXml(response.body());
            final String ack = firstText(doc, "Ack");
            if ("Failure".equalsIgnoreCase(ack)) {
                final String error = Optional.ofNullable(firstText(doc, "LongMessage"))
                        .orElse(Optional.ofNullable(firstText(doc, "ShortMessage")).orElse("unknown error"));
                final boolean scopeIssue = error.toLowerCase().contains("token") || error.toLowerCase().contains("scope")
                        || error.toLowerCase().contains("iaf") || error.toLowerCase().contains("auth");
                throw new IllegalStateException("eBay listing fetch failed: %s%s".formatted(error, scopeIssue
                        ? " - if you connected before the listing permission was added, Disconnect and reconnect eBay under Settings, eBay."
                        : ""));
            }
            final ActivePage active = parseActivePage(doc);
            totalPages = active.totalPages();
            for (final EbayListing l : active.listings()) {
                if (result.stream().noneMatch(r -> r.itemId().equals(l.itemId()))) {
                    result.add(l);
                }
            }
            page++;
        }
        result.sort((a, b) -> a.title().compareToIgnoreCase(b.title()));
        return result;
    }

    record ActivePage(List<EbayListing> listings, int totalPages) {
    }

    /**
     * The listings of a GetMyeBaySelling reply's {@code ActiveList} - and nothing else. eBay sends the Sold and
     * Unsold lists too unless told not to, and their {@code Item}s (past sales, ended relists) were read as
     * listings until 2026-11-30.
     */
    static ActivePage parseActivePage(final org.w3c.dom.Document doc) {
        final org.w3c.dom.Element root = doc.getDocumentElement();
        final org.w3c.dom.Element activeList = root == null ? null : directChild(root, "ActiveList");
        if (activeList == null) {
            return new ActivePage(List.of(), 1);
        }
        final org.w3c.dom.Element pagination = directChild(activeList, "PaginationResult");
        final int totalPages = pagination == null ? 1
                : Optional.ofNullable(directChildText(pagination, "TotalNumberOfPages")).filter(s -> !s.isBlank())
                        .map(Integer::parseInt).orElse(1);
        final org.w3c.dom.Element array = directChild(activeList, "ItemArray");
        final List<EbayListing> out = new ArrayList<>();
        for (final org.w3c.dom.Element item : array == null ? List.<org.w3c.dom.Element>of() : directChildren(array, "Item")) {
            final String itemId = directChildText(item, "ItemID");
            if (itemId.isBlank()) {
                continue;
            }
            final int quantity = Optional.of(childText(item, "QuantityAvailable")).filter(s -> !s.isBlank())
                    .or(() -> Optional.of(childText(item, "Quantity")).filter(s -> !s.isBlank()))
                    .map(Integer::parseInt).orElse(0);
            // SKU read as a DIRECT child only: on a variation listing getElementsByTagName would otherwise
            // return the first nested variation SKU, making the parent row collide with a variation's key.
            out.add(new EbayListing(itemId, directChildText(item, "SKU"), childText(item, "Title"), quantity,
                    childText(item, "GalleryURL"), parseListingVariations(item)));
        }
        return new ActivePage(out, totalPages);
    }

    static ActivePage parseActivePage(final String xml) throws Exception {
        return parseActivePage(parseXml(xml));
    }

    /**
     * Parses the {@code <Variations>} block of an active listing's {@code <Item>} into per-variation SKU +
     * specifics, scoped to direct children so item-level {@code ItemSpecifics} (which reuse {@code NameValueList})
     * aren't mistaken for variation specifics. Returns an empty list for single-variation listings.
     */
    private static List<EbayVariation> parseListingVariations(final org.w3c.dom.Element item) {
        final org.w3c.dom.Element variations = directChild(item, "Variations");
        if (variations == null) {
            return List.of();
        }
        final List<EbayVariation> result = new ArrayList<>();
        for (final org.w3c.dom.Element variation : directChildren(variations, "Variation")) {
            final List<Variation> specifics = new ArrayList<>();
            final org.w3c.dom.Element specificsEl = directChild(variation, "VariationSpecifics");
            if (specificsEl != null) {
                for (final org.w3c.dom.Element nv : directChildren(specificsEl, "NameValueList")) {
                    final String name = childText(nv, "Name");
                    final String value = childText(nv, "Value");
                    if (!name.isBlank() && !value.isBlank()) {
                        specifics.add(new Variation(name, value));
                    }
                }
            }
            if (specifics.isEmpty()) {
                continue;
            }
            final int qty = parseIntOrZero(childText(variation, "Quantity"));
            final int sold = parseIntOrZero(childText(variation, "QuantitySold"));
            result.add(new EbayVariation(childText(variation, "SKU"), specifics, Math.max(0, qty - sold)));
        }
        return result;
    }

    private static int parseIntOrZero(final String s) {
        try {
            return s == null || s.isBlank() ? 0 : Integer.parseInt(s.trim());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    /** Trimmed text of the first direct child element with the given tag name, or {@code ""}. */
    private static String directChildText(final org.w3c.dom.Element parent, final String tag) {
        final org.w3c.dom.Element child = directChild(parent, tag);
        return child == null ? "" : child.getTextContent().trim();
    }

    /** First direct child element with the given tag name, or {@code null}. */
    private static org.w3c.dom.Element directChild(final org.w3c.dom.Element parent, final String tag) {
        final org.w3c.dom.NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            final org.w3c.dom.Node n = children.item(i);
            if (n.getNodeType() == org.w3c.dom.Node.ELEMENT_NODE && tag.equals(n.getNodeName())) {
                return (org.w3c.dom.Element) n;
            }
        }
        return null;
    }

    /** All direct child elements with the given tag name. */
    private static List<org.w3c.dom.Element> directChildren(final org.w3c.dom.Element parent, final String tag) {
        final List<org.w3c.dom.Element> result = new ArrayList<>();
        final org.w3c.dom.NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            final org.w3c.dom.Node n = children.item(i);
            if (n.getNodeType() == org.w3c.dom.Node.ELEMENT_NODE && tag.equals(n.getNodeName())) {
                result.add((org.w3c.dom.Element) n);
            }
        }
        return result;
    }

    private static org.w3c.dom.Document parseXml(final String xml) throws Exception {
        final javax.xml.parsers.DocumentBuilderFactory factory = javax.xml.parsers.DocumentBuilderFactory.newInstance();
        // XXE hardening - we only ever parse eBay's response envelope
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        return factory.newDocumentBuilder().parse(new java.io.ByteArrayInputStream(xml.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private static String firstText(final org.w3c.dom.Document doc, final String tag) {
        final org.w3c.dom.NodeList nodes = doc.getElementsByTagName(tag);
        return nodes.getLength() == 0 ? null : nodes.item(0).getTextContent().trim();
    }

    private static String childText(final org.w3c.dom.Element parent, final String tag) {
        final org.w3c.dom.NodeList nodes = parent.getElementsByTagName(tag);
        return nodes.getLength() == 0 ? "" : nodes.item(0).getTextContent().trim();
    }

    /** Swallowing variant for non-critical calls. */
    private Optional<JsonNode> get(final String path) {
        try {
            return Optional.of(getOrThrow(path));
        } catch (Exception ex) {
            Log.errorf(ex, "EbayApiClient: GET %s failed: %s", path, ex.getMessage());
            return Optional.empty();
        }
    }

    private static List<Variation> parseVariations(final JsonNode lineItem) {
        final List<Variation> result = new ArrayList<>();
        for (final JsonNode v : lineItem.path("variationAspects")) {
            final String name = v.path("name").asText("");
            final String value = v.path("value").asText("");
            if (!name.isBlank()) {
                result.add(new Variation(name, value));
            }
        }
        return result;
    }

    private static Optional<String> parsePersonalization(final JsonNode lineItem) {
        // eBay's documented getOrders schema has no dedicated personalization field (unlike Etsy); check the couple
        // of shapes seen for "Personalize It" listings in case one is present, without assuming a fixed structure.
        final JsonNode custom = lineItem.path("customizedOptions");
        if (custom.isArray() && !custom.isEmpty()) {
            final StringBuilder sb = new StringBuilder();
            for (final JsonNode opt : custom) {
                final String name = opt.path("name").asText("");
                final String value = opt.path("value").asText("");
                if (!value.isBlank()) {
                    sb.append(sb.isEmpty() ? "" : "; ").append(name.isBlank() ? value : name + ": " + value);
                }
            }
            if (!sb.isEmpty()) {
                return Optional.of(sb.toString());
            }
        }
        final String notes = lineItem.path("buyerCustomization").asText("");
        return notes.isBlank() ? Optional.empty() : Optional.of(notes);
    }

    private LineItem parseLineItem(final JsonNode li) {
        return new LineItem(
                li.path("lineItemId").asText(""),
                li.path("sku").asText(""),
                li.path("legacyItemId").asText(""),
                li.path("title").asText(""),
                Math.max(1, li.path("quantity").asInt(1)),
                parseVariations(li),
                parsePersonalization(li),
                // What the buyer paid for the line (all units) after seller discounts, before shipping and tax.
                li.path("discountedLineItemCost").path("value").asDouble(li.path("lineItemCost").path("value").asDouble(0)));
    }

    private Order parseOrder(final JsonNode o) {
        final List<LineItem> lineItems = new ArrayList<>();
        for (final JsonNode li : o.path("lineItems")) {
            lineItems.add(parseLineItem(li));
        }
        return new Order(
                o.path("orderId").asText(""),
                o.path("buyer").path("username").asText("(unknown buyer)"),
                parseInstant(o.path("creationDate").asText("")),
                o.path("orderFulfillmentStatus").asText("NOT_STARTED"),
                lineItems,
                o.path("buyerCheckoutNotes").asText("").strip(),
                "CANCELED".equalsIgnoreCase(o.path("cancelStatus").path("cancelState").asText(""))
                        || "FULLY_REFUNDED".equalsIgnoreCase(o.path("orderPaymentStatus").asText("")),
                o.path("totalMarketplaceFee").path("value").asDouble(0),
                o.path("pricingSummary").path("deliveryCost").path("value").asDouble(0),
                shipBy(o));
    }

    static Optional<Instant> shipBy(final JsonNode order) {
        Optional<Instant> first = Optional.empty();
        for (final JsonNode li : order.path("lineItems")) {
            final String text = li.path("lineItemFulfillmentInstructions").path("shipByDate").asText("");
            try {
                final Instant at = Instant.parse(text);
                first = first.filter(f -> f.isBefore(at)).or(() -> Optional.of(at));
            } catch (java.time.format.DateTimeParseException ex) {
                // no date on this line
            }
        }
        return first;
    }

    private static Instant parseInstant(final String text) {
        try {
            return text.isBlank() ? Instant.EPOCH : Instant.parse(text);
        } catch (Exception ex) {
            return Instant.EPOCH;
        }
    }

    /**
     * Fetches orders that still need fulfillment (NOT_STARTED or IN_PROGRESS), newest first. Throws on failure so
     * the caller can surface the real reason instead of silently showing "no orders".
     */
    public List<Order> getOpenOrders() throws Exception {
        final String filter = java.net.URLEncoder.encode("orderfulfillmentstatus:{NOT_STARTED|IN_PROGRESS}", java.nio.charset.StandardCharsets.UTF_8);
        final String path = "/sell/fulfillment/v1/order?filter=" + filter + "&limit=200";
        final JsonNode root = getOrThrow(path);
        final List<Order> result = new ArrayList<>();
        for (final JsonNode o : root.path("orders")) {
            final Order order = parseOrder(o);
            // A cancelled order keeps its NOT_STARTED fulfilment status, so eBay goes on listing it here. It is
            // not open: leaving it in would queue prints for a sale that no longer exists.
            if (!order.cancelled()) {
                result.add(order);
            }
        }
        result.sort((a, b) -> b.creationDate().compareTo(a.creationDate()));
        return result;
    }

    /**
     * One order by id, whatever state it is in - how the app finds out WHY an order left the open list
     * (shipped, or cancelled). Empty when eBay no longer knows the order.
     */
    public Optional<Order> getOrder(final String orderId) throws Exception {
        try {
            return Optional.of(parseOrder(getOrThrow("/sell/fulfillment/v1/order/"
                    + java.net.URLEncoder.encode(orderId, java.nio.charset.StandardCharsets.UTF_8))));
        } catch (IllegalStateException ex) {
            if (ex.getMessage() != null && ex.getMessage().contains("HTTP 404")) {
                return Optional.empty();
            }
            throw ex;
        }
    }

    /** Every order created since {@code since}, in any state - the sales history behind the Profit page. */
    /** A shipping label bought through eBay: its order (blank when eBay doesn't say) and its cost; a refund is negative. */
    public record LabelCharge(String transactionId, String orderId, Instant date, double amount) {
    }

    /**
     * Shipping labels from the Finances API (GET /sell/finances/v1/transaction, transactionType SHIPPING_LABEL).
     * It lives on apiz.ebay.com, not api.ebay.com. Checked against this account on 2026-10-13: a label shows up
     * the moment it is bought, carries its orderId in most cases (44 of 49 over 90 days), and an order can have
     * more than one (a reprint, a void refunded as a CREDIT).
     */
    public List<LabelCharge> getLabelChargesSince(final Instant since) throws Exception {
        final String from = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
                .withZone(java.time.ZoneOffset.UTC).format(since);
        final String filter = java.net.URLEncoder.encode("transactionType:{SHIPPING_LABEL},transactionDate:[" + from + "..]",
                java.nio.charset.StandardCharsets.UTF_8);
        final String base = config.ebay().sandbox() ? "https://apiz.sandbox.ebay.com" : "https://apiz.ebay.com";
        final List<LabelCharge> result = new ArrayList<>();
        final int pageSize = 200;
        for (int offset = 0; offset < 4000; offset += pageSize) {
            final JsonNode root = getOrThrow("%s/sell/finances/v1/transaction?filter=%s&limit=%d&offset=%d"
                    .formatted(base, filter, pageSize, offset));
            int pageCount = 0;
            for (final JsonNode t : root.path("transactions")) {
                pageCount++;
                final double amount = t.path("amount").path("value").asDouble();
                result.add(new LabelCharge(t.path("transactionId").asText(),
                        t.hasNonNull("orderId") ? t.get("orderId").asText() : "",
                        Instant.parse(t.path("transactionDate").asText()),
                        "CREDIT".equals(t.path("bookingEntry").asText()) ? -amount : amount));
            }
            if (pageCount < pageSize) {
                break;
            }
        }
        return result;
    }

    public List<Order> getOrdersSince(final Instant since) throws Exception {
        final String from = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
                .withZone(java.time.ZoneOffset.UTC).format(since);
        final String filter = java.net.URLEncoder.encode("creationdate:[" + from + "..]", java.nio.charset.StandardCharsets.UTF_8);
        final List<Order> result = new ArrayList<>();
        final int pageSize = 200;
        for (int offset = 0; offset < 4000; offset += pageSize) {
            final JsonNode root = getOrThrow("/sell/fulfillment/v1/order?filter=%s&limit=%d&offset=%d"
                    .formatted(filter, pageSize, offset));
            int pageCount = 0;
            for (final JsonNode o : root.path("orders")) {
                pageCount++;
                result.add(parseOrder(o));
            }
            if (pageCount < pageSize) {
                break;
            }
        }
        return result;
    }

    // ---------------------------------------------------------------------------------------------------------
    // Shipped orders - Trading API GetOrders
    // ---------------------------------------------------------------------------------------------------------

    /**
     * A shipped order as eBay tracks it. eBay itself follows the package and fills in the delivery time, and
     * gives a latest-expected date - which is the whole of what the stuck-package check needs, free. (USPS's own
     * tracking API is closed to labels bought through eBay/Etsy since USPS's 2026-04-01 access controls.)
     *
     * @param estimatedMax latest expected delivery; null when eBay gave none
     * @param deliveredAt  when eBay saw it delivered; null while on the way
     */
    public record Shipment(String orderId, String buyer, String items, Instant shippedAt, String carrier,
            String tracking, Instant estimatedMax, Instant deliveredAt) {

        public boolean delivered() {
            return deliveredAt != null;
        }

        /** The carrier's public tracking page, or empty when there is no number. */
        public String trackingUrl() {
            if (tracking == null || tracking.isBlank()) {
                return "";
            }
            final String n = java.net.URLEncoder.encode(tracking, java.nio.charset.StandardCharsets.UTF_8);
            final String c = carrier == null ? "" : carrier.toUpperCase(java.util.Locale.ROOT);
            if (c.contains("UPS") && !c.contains("USPS")) {
                return "https://www.ups.com/track?tracknum=" + n;
            }
            if (c.contains("FEDEX")) {
                return "https://www.fedex.com/fedextrack/?trknbr=" + n;
            }
            return "https://tools.usps.com/go/TrackConfirmAction?tLabels=" + n;
        }
    }

    /**
     * Orders shipped in the last {@code days} days (eBay's limit is 30, counted on last change), with eBay's
     * tracking number, latest expected delivery and actual delivery. Uses the Trading API scope the listing
     * fetch already needs.
     */
    public List<Shipment> getShipments(final int days) throws Exception {
        final Optional<String> token = oauth.getValidAccessToken();
        if (token.isEmpty()) {
            throw new IllegalStateException("Not connected to eBay - connect under Settings, eBay.");
        }
        final List<Shipment> result = new ArrayList<>();
        for (int page = 1; page <= 10; page++) {
            final String body = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <GetOrdersRequest xmlns="urn:ebay:apis:eBLBaseComponents">
                      <NumberOfDays>%d</NumberOfDays>
                      <OrderRole>Seller</OrderRole>
                      <DetailLevel>ReturnAll</DetailLevel>
                      <Pagination>
                        <EntriesPerPage>100</EntriesPerPage>
                        <PageNumber>%d</PageNumber>
                      </Pagination>
                    </GetOrdersRequest>
                    """.formatted(Math.max(1, Math.min(30, days)), page);
            final HttpRequest request = HttpRequest.newBuilder(URI.create(tradingApiUrl()))
                    .timeout(config.ebay().timeout())
                    .header("X-EBAY-API-COMPATIBILITY-LEVEL", "1193")
                    .header("X-EBAY-API-CALL-NAME", "GetOrders")
                    .header("X-EBAY-API-SITEID", "0")
                    .header("X-EBAY-API-IAF-TOKEN", token.get())
                    .header("Content-Type", "text/xml")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            final HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 300) {
                throw new IllegalStateException("eBay GetOrders returned HTTP %d: %s"
                        .formatted(response.statusCode(), truncate(response.body())));
            }
            final org.w3c.dom.Document doc = parseXml(response.body());
            if ("Failure".equalsIgnoreCase(firstText(doc, "Ack"))) {
                throw new IllegalStateException("eBay GetOrders failed: " + Optional.ofNullable(firstText(doc, "LongMessage"))
                        .orElse(Optional.ofNullable(firstText(doc, "ShortMessage")).orElse("unknown error")));
            }
            result.addAll(parseShipments(doc));
            if (!"true".equalsIgnoreCase(firstText(doc, "HasMoreOrders"))) {
                break;
            }
        }
        result.sort(java.util.Comparator.comparing(Shipment::shippedAt).reversed());
        return result;
    }

    static List<Shipment> parseShipments(final String xml) throws Exception {
        return parseShipments(parseXml(xml));
    }

    private static List<Shipment> parseShipments(final org.w3c.dom.Document doc) {
        final List<Shipment> out = new ArrayList<>();
        final org.w3c.dom.NodeList orders = doc.getElementsByTagName("Order");
        for (int i = 0; i < orders.getLength(); i++) {
            final org.w3c.dom.Element order = (org.w3c.dom.Element) orders.item(i);
            final Instant shipped = instant(directChildText(order, "ShippedTime"));
            if (shipped == null || "Cancelled".equalsIgnoreCase(directChildText(order, "OrderStatus"))) {
                continue;
            }
            final List<String> items = new ArrayList<>();
            final java.util.LinkedHashSet<String> numbers = new java.util.LinkedHashSet<>();
            String carrier = "";
            Instant estMax = null;
            Instant delivered = null;
            boolean allDelivered = true;
            final org.w3c.dom.NodeList txs = order.getElementsByTagName("Transaction");
            for (int t = 0; t < txs.getLength(); t++) {
                final org.w3c.dom.Element tx = (org.w3c.dom.Element) txs.item(t);
                final String qty = directChildText(tx, "QuantityPurchased");
                final String title = childText(tx, "Title");
                if (!title.isBlank()) {
                    items.add(("1".equals(qty) || qty.isBlank() ? "" : qty + "× ") + title);
                }
                final org.w3c.dom.NodeList tds = tx.getElementsByTagName("ShipmentTrackingDetails");
                for (int d = 0; d < tds.getLength(); d++) {
                    final org.w3c.dom.Element td = (org.w3c.dom.Element) tds.item(d);
                    final String n = childText(td, "ShipmentTrackingNumber");
                    if (!n.isBlank()) {
                        numbers.add(n);
                        carrier = carrier.isBlank() ? childText(td, "ShippingCarrierUsed") : carrier;
                    }
                }
                final Instant max = Optional.ofNullable(instant(childText(tx, "EstimatedDeliveryTimeMax")))
                        .orElse(instant(childText(tx, "MaxNativeEstimatedDeliveryTime")));
                if (max != null && (estMax == null || max.isAfter(estMax))) {
                    estMax = max;
                }
                final Instant got = instant(childText(tx, "ActualDeliveryTime"));
                if (got == null) {
                    allDelivered = false;
                } else if (delivered == null || got.isAfter(delivered)) {
                    delivered = got;
                }
            }
            // The order-level package info carries the delivery for single-package orders.
            final org.w3c.dom.Element selected = directChild(order, "ShippingServiceSelected");
            final Instant orderLevel = selected == null ? null : instant(childText(selected, "ActualDeliveryTime"));
            if (orderLevel != null) {
                delivered = delivered == null || orderLevel.isAfter(delivered) ? orderLevel : delivered;
                allDelivered = true;
            }
            out.add(new Shipment(directChildText(order, "OrderID"), directChildText(order, "BuyerUserID"),
                    String.join(", ", items), shipped, carrier, String.join(" ", numbers), estMax,
                    allDelivered && txs.getLength() > 0 || orderLevel != null ? delivered : null));
        }
        return out;
    }

    private static Instant instant(final String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(s.trim());
        } catch (java.time.format.DateTimeParseException ex) {
            return null;
        }
    }

    public boolean isConnected() {
        return oauth.isConnected();
    }

}
