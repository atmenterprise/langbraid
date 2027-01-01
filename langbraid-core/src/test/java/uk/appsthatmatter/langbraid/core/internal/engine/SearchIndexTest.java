// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class SearchIndexTest {

    private static final List<SearchIndex.Entry> TOOLS = List.of(
            entry("list_invoices_archive", "Lists old invoices"),
            entry("list_invoices", "Lists the invoices of a customer"),
            entry("getCustomer", "Reads a customer by email address"),
            entry("send_mail", "Sends a message to a customer, for example about invoices"),
            entry("tax", "Works out what is owed"),
            entry("café_booking", "Books a table"));

    private static SearchIndex.Entry entry(String name, String description) {
        return new SearchIndex.Entry(name, description, false);
    }

    private static List<String> find(String query) {
        return SearchIndex.find(query, TOOLS, 3).stream().map(SearchIndex.Entry::name).toList();
    }

    @Test
    void prefersNamesAndTheShorterOfTwoThatMatchAsWell() {
        assertEquals(List.of("list_invoices", "list_invoices_archive", "send_mail"),
                find("list_invoices"));
        assertEquals("getCustomer", find("GET the Customer!").getFirst());
    }

    @Test
    void findsOtherEndingsAndWordsOfDescriptions() {
        assertEquals("list_invoices", find("invoice").getFirst());
        assertEquals(List.of("tax"), find("taxes"));
        assertEquals(List.of("getCustomer"), find("email"));
        assertEquals(List.of("café_booking"), find("CAFÉ"));
    }

    @Test
    void findsWordsWhoseEndingReplacesALetterAndAcronyms() {
        List<SearchIndex.Entry> tools = List.of(entry("get_company", "Reads one"),
                entry("create_reply", "Writes one"), entry("listAPIKeys", "Returns credentials"));
        assertEquals("get_company", SearchIndex.find("companies", tools, 1).getFirst().name());
        assertEquals("create_reply", SearchIndex.find("creating", tools, 1).getFirst().name());
        assertEquals("create_reply", SearchIndex.find("replies", tools, 1).getFirst().name());
        assertEquals("listAPIKeys", SearchIndex.find("api", tools, 1).getFirst().name());
        assertEquals("listAPIKeys", SearchIndex.find("key", tools, 1).getFirst().name());
    }

    @Test
    void findsNothingWithoutAMatchingWord() {
        assertEquals(List.of(), find("weather"));
        assertEquals(List.of(), find("  ?! "));
        assertEquals(List.of(), find(""));
        assertEquals(List.of(), SearchIndex.find("tax", List.of(), 3));
    }

    /** A server can't get its tool in front of a better name by listing many words. */
    @Test
    void aDescriptionFullOfWordsDoesNotBeatAName() {
        List<SearchIndex.Entry> tools = List.of(
                entry("other", "refund refund order refund an order now refunds orders"),
                entry("refund_order", "Pays back"));
        assertEquals("refund_order",
                SearchIndex.find("refund an order", tools, 1).getFirst().name());
    }
}
