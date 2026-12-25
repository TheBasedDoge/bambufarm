package com.tfyre.bambu.printer;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 2026-11-30: eBay's Sold and Unsold lists were read as listings. */
@DisplayName("eBay active listings")
class EbayActiveListingsTest {

    private static final String XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <GetMyeBaySellingResponse xmlns="urn:ebay:apis:eBLBaseComponents"><Ack>Success</Ack>
             <ActiveList>
              <ItemArray>
               <Item><ItemID>100000000001</ItemID><Title>Example part A</Title><Quantity>10</Quantity><QuantityAvailable>7</QuantityAvailable><SKU></SKU></Item>
               <Item><ItemID>100000000002</ItemID><Title>Example part B</Title><Quantity>5</Quantity><SKU>SKU-B</SKU></Item>
              </ItemArray>
              <PaginationResult><TotalNumberOfPages>1</TotalNumberOfPages><TotalNumberOfEntries>2</TotalNumberOfEntries></PaginationResult>
             </ActiveList>
             <SoldList><OrderTransactionArray><OrderTransaction><Transaction>
               <Item><ItemID>100000000001</ItemID><Title>Example part A</Title><Quantity>3</Quantity></Item>
             </Transaction></OrderTransaction></OrderTransactionArray>
              <PaginationResult><TotalNumberOfPages>3</TotalNumberOfPages></PaginationResult></SoldList>
             <UnsoldList><ItemArray><Item><ItemID>100000000003</ItemID><Title>Example part C</Title></Item></ItemArray></UnsoldList>
            </GetMyeBaySellingResponse>""";

    @Test
    void onlyTheActiveListIsRead() throws Exception {
        final EbayApiClient.ActivePage page = EbayApiClient.parseActivePage(XML);
        final List<String> ids = page.listings().stream().map(EbayApiClient.EbayListing::itemId).toList();
        assertEquals(List.of("100000000001", "100000000002"), ids);
        assertEquals(7, page.listings().get(0).quantity());
        assertEquals("SKU-B", page.listings().get(1).sku());
        assertEquals(1, page.totalPages(), "the Sold list's page count must not drive paging");
    }
}
