package com.rokid.context.phone.ui.settings.modelprivacy

import com.rokid.context.work.frames.detect.OwnedVehicle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleChangesTest {
    private val list = mutableListOf(VehicleRow("A", "car", "AB1234"), VehicleRow("B", "car", "CD5678"), VehicleRow("C", "car", "EF9012"))
    private var shown = list.toList()
    private val removed = ArrayList<Int>()
    private val gate = CompletableDeferred<Unit>()
    private val job = Job()
    private val changes = VehicleChanges(
        CoroutineScope(job + Dispatchers.Default), Dispatchers.IO, { list.toList() }, { v -> list += VehicleRow(v.label, v.type, v.registration); true },
        { i -> runBlocking { gate.await() }; removed += i; list.removeAt(i) }, { shown }, { shown = it },
    )

    @Test fun aSecondQuickTapOnARemoveDoesNothingWhileTheFirstRuns() {
        changes.remove(0); changes.remove(1); changes.remove(1)
        gate.complete(Unit)
        runBlocking { while (shown.size != 2) kotlinx.coroutines.delay(10) }
        assertEquals(listOf(0), removed); assertEquals(listOf("B", "C"), shown.map { it.label })
    }

    @Test fun anAddWhileAChangeRunsIsRefusedAndAnInvalidOrDuplicateOneIsToo() {
        assertFalse(changes.add("X", "plane", "AB9999")); assertFalse(changes.add("X", "car", "ab 1234"))   // bad kind; plate already there
        changes.remove(0)
        assertFalse(changes.add("Y", "car", "ZZ1111"))
        gate.complete(Unit)
        runBlocking { while (shown.size != 2) kotlinx.coroutines.delay(10) }
        runBlocking { kotlinx.coroutines.delay(50) }
        assertTrue(changes.add("Y", "car", "ZZ1111"))
        runBlocking { while (shown.size != 3) kotlinx.coroutines.delay(10) }
        assertEquals("ZZ1111", shown.last().plate)
    }
}
