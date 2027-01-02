package com.yashraj.ultron

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactsTest {
    private val book = listOf(
        Contacts.Entry(1, "Rahul Sharma", "98765 43210"), Contacts.Entry(2, "Rahul Office", "9876500045"),
        Contacts.Entry(3, "Priya", "9123456780", mobile = false), Contacts.Entry(3, "Priya", "9123456781"),
        Contacts.Entry(4, "Amit", "9000000011"), Contacts.Entry(5, "Amit", "9000000022"), Contacts.Entry(6, "Mummy", "9000000033"),
        Contacts.Entry(7, "Suresh Kumar", "9000000044"), Contacts.Entry(8, "Suresh Kumar", "+91 90000 00044"), Contacts.Entry(9, "राहुल", "9000000055"),
    )
    private fun names(q: String) = Contacts.match(q, book).people.map { it.name }

    @Test fun oneClearMatchIsSure() {
        for (q in listOf("Priya", "rahul sharma", "Suresh", "my mummy", "राहुल")) { val f = Contacts.match(q, book); assertTrue(q, f.sure); assertEquals(q, 1, f.people.size) }
        assertEquals("9123456781", Contacts.match("Priya", book).people[0].number) // mobile before landline
    }
    @Test fun severalMatchesAreAllReturned() {
        assertEquals(listOf("Rahul Sharma", "Rahul Office"), names("Rahul"))
        assertEquals("Rahul Sharma or Rahul Office", Contacts.spokenList(Contacts.match("Rahul", book).people))
        assertEquals("Amit ending 11 or Amit ending 22", Contacts.spokenList(Contacts.match("Amit", book).people))
    }
    @Test fun lastDigitsPickOne() {
        for (q in listOf("Amit 22", "Amit ending 22", "Amit ending in 22")) assertEquals(q, listOf("9000000022"), Contacts.match(q, book).people.map { it.number })
    }
    @Test fun guessesAreNeverSure() {
        for (q in listOf("mom", "Preya", "Surech")) { val f = Contacts.match(q, book); assertFalse(q, f.sure); assertEquals(q, 1, f.people.size) }
        assertTrue(names("Zubin").isEmpty()); assertTrue(names("").isEmpty())
    }
    @Test fun numbersAreDialable() {
        assertEquals("+919876543210", Contacts.dialable("98765 43210")); assertEquals("+919876543210", Contacts.dialable("098765-43210"))
        assertEquals("+919876543210", Contacts.dialable("+91 98765 43210")); assertEquals("+919876543210", Contacts.dialable("919876543210"))
        assertEquals("+14155550100", Contacts.dialable("0014155550100")); assertEquals("112", Contacts.dialable("112"))
    }
    @Test fun onlyClearWordsDeclineACall() {
        for (w in listOf("decline", "reject", "cut the call", "hang up")) assertEquals(w, "decline", CallAssistant.choice(w, true))
        for (w in listOf("no", "cut", "busy", "ignore", "[unk]", "")) assertEquals(w, "", CallAssistant.choice(w, true))
        assertEquals("", CallAssistant.choice("decline", false)) // half-heard never rejects a call
        assertEquals("answer", CallAssistant.choice("answer", false)); assertEquals("answer", CallAssistant.choice("yes", true)); assertEquals("", CallAssistant.choice("yes", false))
        assertEquals("message", CallAssistant.choice("send a message", true)); assertEquals("screen", CallAssistant.choice("who is it", true))
    }
}
