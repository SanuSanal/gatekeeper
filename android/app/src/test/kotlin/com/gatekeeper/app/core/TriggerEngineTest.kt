package com.gatekeeper.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TriggerEngineTest {

    // ---- 1. Scenario B ------------------------------------------------------------------

    @Test
    fun `1 enter geofence while driving the car calls immediately`() {
        val h = EngineHarness()
        h.startOutside()
        h.drivingInCar()
        h.advanceSeconds(30)
        assertEquals(0, h.calls.size)

        h.enter()

        assertEquals("no delay for Scenario B", 1, h.calls.size)
        assertEquals(TriggerSource.ENTER_WITH_CAR_BLUETOOTH, h.calls.single().source)
        assertTrue(h.timers.isEmpty())
    }

    @Test
    fun `1b immediate trigger disabled falls back to delayed revalidation`() {
        val h = EngineHarness(config = EngineConfig(immediateTriggerEnabled = false))
        h.startOutside()
        h.drivingInCar()
        h.advanceSeconds(30)
        h.enter()
        assertEquals(0, h.calls.size)
        h.advance(5_000)
        assertEquals(1, h.calls.size)
        assertEquals(TriggerSource.ENTER_WITH_CAR_BLUETOOTH, h.calls.single().source)
    }

    @Test
    fun `1c entering while only IN_VEHICLE is active waits for the car and never calls alone`() {
        val h = EngineHarness()
        h.startOutside()
        h.inVehicle(true)
        h.advanceSeconds(30)
        h.enter()
        assertEquals(0, h.calls.size)
        h.advanceSeconds(600)
        assertEquals(0, h.calls.size)
        assertEquals(Phase.WAITING_FOR_VEHICLE_SIGNAL, h.phase())
    }

    // ---- 2. Walking in ---------------------------------------------------------------

    @Test
    fun `2 enter geofence while walking does not call`() {
        val h = EngineHarness()
        h.startOutside()
        h.inVehicle(false)
        h.advanceSeconds(10)
        h.enter()
        h.advanceSeconds(600)
        assertEquals(0, h.calls.size)
        assertEquals(Phase.WAITING_FOR_VEHICLE_SIGNAL, h.phase())
    }

    @Test
    fun `2b enter with unknown vehicle state does not call`() {
        val h = EngineHarness()
        h.startOutside()
        h.enter()
        h.advanceSeconds(600)
        assertEquals(0, h.calls.size)
    }

    @Test
    fun `2c car connecting after entering on foot calls after the delay`() {
        val h = EngineHarness()
        h.startOutside()
        h.enter()
        h.advanceSeconds(120)
        h.carBluetooth(true)
        h.advanceSeconds(5)
        assertEquals(1, h.calls.size)
        assertEquals(TriggerSource.CAR_BLUETOOTH, h.calls.single().source)
    }

    // ---- 3. IN_VEHICLE alone never calls (misfires at home) ------------------------------

    @Test
    fun `3 already inside and IN_VEHICLE becomes active never calls`() {
        val h = EngineHarness()
        h.startInside()
        assertEquals(Phase.WAITING_FOR_VEHICLE_SIGNAL, h.phase())

        h.inVehicle(true) // e.g. the phone carried around the house
        assertEquals(Phase.WAITING_FOR_VEHICLE_SIGNAL, h.phase())
        assertTrue(h.timers.isEmpty())
        assertTrue("no decision window for IN_VEHICLE alone", h.wakes.isEmpty())
        h.advanceSeconds(600)
        assertEquals(0, h.calls.size)
    }

    @Test
    fun `3a IN_VEHICLE at home after the quiet period never calls, the car still does`() {
        val h = EngineHarness()
        h.startOutside()
        h.drivingInCar()
        h.advanceSeconds(10)
        h.enter() // arrival call
        assertEquals(1, h.calls.size)
        h.advanceSeconds(60)
        h.carBluetooth(false) // parked
        h.inVehicle(false)
        h.advanceSeconds(3600) // re-armed by now
        h.inVehicle(true) // false IN_VEHICLE at home
        h.advanceSeconds(600)
        h.inVehicle(false)
        h.advanceSeconds(60)
        h.inVehicle(true)
        h.advanceSeconds(600)
        assertEquals(1, h.calls.size)
        h.carBluetooth(true) // actually leaving
        h.advanceSeconds(5)
        assertEquals(2, h.calls.size)
        assertEquals(TriggerSource.CAR_BLUETOOTH, h.calls.last().source)
    }

    @Test
    fun `3b configured delay is honoured`() {
        val h = EngineHarness(config = EngineConfig(delayMs = 12_000))
        h.startInside()
        h.carBluetooth(true)
        h.advance(11_999)
        assertEquals(0, h.calls.size)
        h.advance(1)
        assertEquals(1, h.calls.size)
    }

    // ---- 4. Car connects while the geofence wrongly says outside: fresh location check --------

    /** Parked at home overnight, then a false geofence EXIT while still at home (as in the 1.0.6 field log). */
    private fun parkedAtHomeThenFalseExit(config: EngineConfig = EngineConfig()): EngineHarness {
        val h = EngineHarness(config = config)
        h.startInside()
        h.advanceSeconds(8 * 3600)
        h.exit() // false EXIT: the phone never left
        h.advanceSeconds(13 * 60)
        return h
    }

    @Test
    fun `4 field log replay - car connects after a false EXIT and location confirms the parking spot`() {
        val h = parkedAtHomeThenFalseExit()
        assertEquals(GeofenceState.OUTSIDE, h.state.geofence)
        h.carBluetooth(true)
        assertEquals("one location fix requested", 1, h.locationRequests.size)
        assertTrue("decision window keeps the process alive", WakeReason.CAR_BLUETOOTH in h.wakes)
        assertEquals(0, h.calls.size)
        h.inVehicle(true)
        h.advanceSeconds(3)
        h.locationFix(distanceMeters = 20.0, accuracyMeters = 8.0)
        assertEquals(GeofenceState.INSIDE, h.state.geofence)
        assertEquals("delayed, revalidated path", 0, h.calls.size)
        h.advance(4_999)
        assertEquals(0, h.calls.size)
        h.advance(1)
        assertEquals(1, h.calls.size)
        assertEquals(TriggerSource.CAR_BLUETOOTH_LOCATION_CONFIRMED, h.calls.single().source)
        // The geofence catching up (ENTER), then the real departure (EXIT), never call again.
        h.advanceSeconds(60)
        h.enter()
        h.advanceSeconds(25)
        h.exit()
        h.advanceSeconds(600)
        assertEquals(1, h.calls.size)
    }

    @Test
    fun `4b location fix away from the parking spot does not call`() {
        val h = EngineHarness()
        h.startOutside()
        h.carBluetooth(true) // e.g. leaving work
        h.locationFix(distanceMeters = 12_000.0, accuracyMeters = 5.0)
        h.advanceSeconds(600)
        assertEquals(0, h.calls.size)
        assertEquals(GeofenceState.OUTSIDE, h.state.geofence)
    }

    @Test
    fun `4c no location fix does not call`() {
        val h = parkedAtHomeThenFalseExit()
        h.carBluetooth(true)
        h.advanceSeconds(30)
        h.locationFix(distanceMeters = null, accuracyMeters = null)
        h.advanceSeconds(600)
        assertEquals(0, h.calls.size)
        assertNull(h.state.locationCheckToken)
    }

    @Test
    fun `4d a vague fix whose accuracy circle crosses the geofence edge does not call`() {
        val h = parkedAtHomeThenFalseExit() // radius 150 m
        h.carBluetooth(true)
        h.locationFix(distanceMeters = 100.0, accuracyMeters = 80.0)
        h.advanceSeconds(600)
        assertEquals(0, h.calls.size)
    }

    @Test
    fun `4e a fix whose accuracy circle just fits inside the geofence calls`() {
        val h = parkedAtHomeThenFalseExit() // radius 150 m
        h.carBluetooth(true)
        h.locationFix(distanceMeters = 100.0, accuracyMeters = 50.0)
        h.advanceSeconds(5)
        assertEquals(1, h.calls.size)
    }

    @Test
    fun `4f the configured radius is used`() {
        val h = parkedAtHomeThenFalseExit(EngineConfig(radiusMeters = 300.0))
        h.carBluetooth(true)
        h.locationFix(distanceMeters = 200.0, accuracyMeters = 60.0)
        h.advanceSeconds(5)
        assertEquals(1, h.calls.size)
    }

    @Test
    fun `4g a fix without an accuracy estimate does not call`() {
        val h = parkedAtHomeThenFalseExit()
        h.carBluetooth(true)
        h.locationFix(distanceMeters = 10.0, accuracyMeters = null)
        h.advanceSeconds(600)
        assertEquals(0, h.calls.size)
    }

    @Test
    fun `4h car disconnecting before the fix arrives does not call`() {
        val h = parkedAtHomeThenFalseExit()
        h.carBluetooth(true)
        h.advanceSeconds(5)
        h.carBluetooth(false)
        h.locationFix(distanceMeters = 10.0, accuracyMeters = 5.0)
        h.advanceSeconds(600)
        assertEquals(0, h.calls.size)
    }

    @Test
    fun `4i geofence ENTER during the location check is handled once`() {
        val h = EngineHarness()
        h.startOutside()
        h.carBluetooth(true)
        h.inVehicle(true)
        h.advanceSeconds(2)
        h.enter() // arrival while the fix is still being computed
        assertEquals(1, h.calls.size)
        assertEquals(TriggerSource.ENTER_WITH_CAR_BLUETOOTH, h.calls.single().source)
        h.locationFix(distanceMeters = 10.0, accuracyMeters = 5.0)
        h.advanceSeconds(600)
        assertEquals(1, h.calls.size)
    }

    @Test
    fun `4j a fix with an unknown token is ignored`() {
        val h = parkedAtHomeThenFalseExit()
        h.carBluetooth(true)
        h.send(Event.LocationFix(h.now, token = 999, distanceMeters = 10.0, accuracyMeters = 5.0))
        h.advanceSeconds(60)
        assertEquals(0, h.calls.size)
        assertEquals(GeofenceState.OUTSIDE, h.state.geofence)
    }

    @Test
    fun `4k a location check lost with the process never calls`() {
        val h = parkedAtHomeThenFalseExit()
        h.carBluetooth(true)
        val token = h.locationRequests.single()
        val r = h.recreateProcess()
        assertNull(r.state.locationCheckToken)
        r.send(Event.LocationFix(r.now, token, distanceMeters = 10.0, accuracyMeters = 5.0))
        r.advanceSeconds(60)
        assertEquals(0, r.calls.size)
    }

    @Test
    fun `4l car disconnecting during the delay after a location confirm cancels the call`() {
        val h = parkedAtHomeThenFalseExit()
        h.carBluetooth(true)
        h.locationFix(distanceMeters = 10.0, accuracyMeters = 5.0)
        h.advanceSeconds(2)
        h.carBluetooth(false)
        h.advanceSeconds(60)
        assertEquals(0, h.calls.size)
    }

    @Test
    fun `4m a real EXIT during the delay after a location confirm cancels the call`() {
        val h = parkedAtHomeThenFalseExit()
        h.carBluetooth(true)
        h.locationFix(distanceMeters = 10.0, accuracyMeters = 5.0)
        h.advanceSeconds(2)
        h.exit()
        h.advanceSeconds(60)
        assertEquals(0, h.calls.size)
    }

    @Test
    fun `4n a location confirm respects the cooldown`() {
        val h = EngineHarness()
        h.startOutside()
        h.carBluetooth(true)
        h.locationFix(distanceMeters = 5_000.0) // still on the way
        h.inVehicle(true)
        h.enter()
        assertEquals(1, h.calls.size) // arrival
        h.advanceSeconds(30)
        h.carBluetooth(false)
        h.exit() // false EXIT right after parking
        h.advanceSeconds(30)
        h.carBluetooth(true) // moving the car within the cooldown
        h.locationFix(distanceMeters = 10.0, accuracyMeters = 5.0)
        h.advanceSeconds(60)
        assertEquals(1, h.calls.size)
        assertTrue(h.state.lastTrigger!!.decision.contains("cooldown"))
    }

    @Test
    fun `4o stopping monitoring during the location check never calls`() {
        val h = parkedAtHomeThenFalseExit()
        h.carBluetooth(true)
        h.stop()
        h.locationFix(distanceMeters = 10.0, accuracyMeters = 5.0)
        h.advanceSeconds(60)
        assertEquals(0, h.calls.size)
    }

    @Test
    fun `4p car connecting before the geofence state is known checks location`() {
        val h = EngineHarness()
        h.start()
        h.advanceSeconds(1)
        h.carBluetooth(true) // geofence still UNKNOWN
        assertEquals(1, h.locationRequests.size)
        h.locationFix(distanceMeters = 10.0, accuracyMeters = 5.0)
        h.enter() // the initial-sync ENTER arrives late
        h.advanceSeconds(5)
        assertEquals(1, h.calls.size)
        h.advanceSeconds(600)
        assertEquals(1, h.calls.size)
    }

    @Test
    fun `4q car connecting while already inside needs no location check`() {
        val h = EngineHarness()
        h.startInside()
        h.carBluetooth(true)
        assertTrue(h.locationRequests.isEmpty())
        h.advanceSeconds(5)
        assertEquals(1, h.calls.size)
    }

    @Test
    fun `4r test mode simulates the location-confirmed call`() {
        val h = parkedAtHomeThenFalseExit(EngineConfig(testMode = true))
        h.carBluetooth(true)
        h.locationFix(distanceMeters = 10.0, accuracyMeters = 5.0)
        h.advanceSeconds(5)
        assertEquals(0, h.calls.size)
        assertEquals(1, h.simulatedCalls.size)
    }

    // ---- 5. Overlapping signals ---------------------------------------------------------

    @Test
    fun `5 car Bluetooth and IN_VEHICLE together inside produce exactly one call`() {
        val h = EngineHarness()
        h.startInside()
        h.inVehicle(true)
        h.carBluetooth(true)
        h.advanceSeconds(1)
        h.inVehicle(false)
        h.inVehicle(true)
        h.advanceSeconds(600)
        assertEquals(1, h.calls.size)
    }

    // ---- 6-8. Cancellation ----------------------------------------------------------------

    @Test
    fun `6 exit geofence during the delay cancels the call`() {
        val h = EngineHarness()
        h.startInside()
        h.carBluetooth(true)
        h.advanceSeconds(2)
        h.exit()
        h.advanceSeconds(30)
        assertEquals(0, h.calls.size)
        assertTrue(h.timers.isEmpty())
        assertEquals(Phase.MONITORING_OUTSIDE, h.phase())
    }

    @Test
    fun `7 stop monitoring during the delay cancels the call`() {
        val h = EngineHarness()
        h.startInside()
        h.carBluetooth(true)
        h.advanceSeconds(2)
        h.stop()
        h.advanceSeconds(30)
        assertEquals(0, h.calls.size)
        assertTrue(h.timers.isEmpty())
        assertEquals(Phase.STOPPED, h.phase())
    }

    @Test
    fun `8 IN_VEHICLE ending during the delay does not cancel a car-confirmed call`() {
        val h = EngineHarness()
        h.startInside()
        h.carBluetooth(true)
        h.inVehicle(true)
        h.advanceSeconds(2)
        h.inVehicle(false)
        h.advanceSeconds(30)
        assertEquals(1, h.calls.size)
    }

    @Test
    fun `8d car disconnecting during the delay cancels the call even while IN_VEHICLE`() {
        val h = EngineHarness()
        h.startInside()
        h.carBluetooth(true)
        h.inVehicle(true)
        h.advanceSeconds(2)
        h.carBluetooth(false)
        h.advanceSeconds(30)
        assertEquals(0, h.calls.size)
    }

    // ---- 9. Duplicates ------------------------------------------------------------------------

    @Test
    fun `9 duplicate geofence events do not cause duplicate calls`() {
        val h = EngineHarness()
        h.startOutside()
        h.drivingInCar()
        h.advanceSeconds(10)
        h.enter()
        h.enter()
        h.advanceSeconds(1)
        h.enter()
        h.advanceSeconds(600) // well past cooldown
        h.enter()
        assertEquals(1, h.calls.size)
    }

    @Test
    fun `9b duplicate connect events do not schedule twice`() {
        val h = EngineHarness()
        h.startInside()
        h.carBluetooth(true)
        h.advanceSeconds(1)
        h.carBluetooth(true)
        h.advanceSeconds(10)
        assertEquals(1, h.calls.size)
    }

    // ---- 10. New arrival after genuine exit -------------------------------------------------

    @Test
    fun `10 re-entering after a genuine exit allows a new trigger`() {
        val h = EngineHarness()
        h.startOutside()
        h.drivingInCar()
        h.advanceSeconds(10)
        h.enter()
        assertEquals(1, h.calls.size)
        h.advanceSeconds(240) // past the 3 min cooldown
        h.exit()
        h.advanceSeconds(120)
        h.enter()
        assertEquals(2, h.calls.size)
    }

    // ---- 11. Cooldown ---------------------------------------------------------------------------

    @Test
    fun `11 cooldown prevents a second call even after exit and re-entry`() {
        val h = EngineHarness()
        h.startOutside()
        h.drivingInCar()
        h.advanceSeconds(10)
        h.enter()
        assertEquals(1, h.calls.size)
        h.advanceSeconds(30)
        h.exit()
        h.advanceSeconds(30)
        h.enter() // 60 s after the call, inside the 3 min cooldown
        assertEquals(1, h.calls.size)
        assertTrue(h.state.lastTrigger!!.decision.contains("cooldown"))
    }

    @Test
    fun `11b cooldown is configurable`() {
        val h = EngineHarness(config = EngineConfig(cooldownMs = 60_000))
        h.startOutside()
        h.drivingInCar()
        h.advanceSeconds(10)
        h.enter()
        h.advanceSeconds(30)
        h.exit()
        h.advanceSeconds(40)
        h.enter() // 70 s after the call
        assertEquals(2, h.calls.size)
    }

    @Test
    fun `11c cooldown checked again at revalidation time`() {
        val h = EngineHarness(config = EngineConfig(cooldownMs = 60_000))
        h.startOutside()
        h.drivingInCar()
        h.advanceSeconds(10)
        h.enter()
        assertEquals(1, h.calls.size)
        assertEquals(Phase.COOLDOWN, h.phase())
        h.advanceSeconds(61)
        assertEquals(Phase.MONITORING_INSIDE, h.phase())
    }

    // ---- 12. SIM / prerequisites ------------------------------------------------------------

    @Test
    fun `12 SIM unavailable places no call and reports an error`() {
        val h = EngineHarness()
        h.startOutside(Prerequisites(permissionsOk = true, gateNumberValid = true, simAvailable = false))
        h.drivingInCar()
        h.advanceSeconds(10)
        h.enter()
        h.advanceSeconds(30)
        assertEquals(0, h.calls.size)
        assertTrue(h.errors.any { it.reason == ErrorReason.SIM_UNAVAILABLE })
    }

    @Test
    fun `12b SIM removed during the delay cancels the pending call and reports`() {
        val h = EngineHarness()
        h.startInside()
        h.carBluetooth(true)
        h.advanceSeconds(2)
        h.prerequisites(Prerequisites(permissionsOk = true, gateNumberValid = true, simAvailable = false))
        h.advanceSeconds(30)
        assertEquals(0, h.calls.size)
        assertTrue(h.errors.any { it.reason == ErrorReason.SIM_UNAVAILABLE })
    }

    @Test
    fun `12c permission revoked during the delay cancels the pending call`() {
        val h = EngineHarness()
        h.startInside()
        h.carBluetooth(true)
        h.advanceSeconds(2)
        h.prerequisites(Prerequisites(permissionsOk = false, gateNumberValid = true, simAvailable = true))
        h.advanceSeconds(30)
        assertEquals(0, h.calls.size)
        assertTrue(h.errors.any { it.reason == ErrorReason.PERMISSIONS_MISSING })
    }

    @Test
    fun `12d invalid gate number blocks the call`() {
        val h = EngineHarness()
        h.startInside(Prerequisites(permissionsOk = true, gateNumberValid = false, simAvailable = true))
        h.carBluetooth(true)
        h.advanceSeconds(30)
        assertEquals(0, h.calls.size)
        assertTrue(h.errors.any { it.reason == ErrorReason.GATE_NUMBER_INVALID })
    }

    @Test
    fun `12e failed call outcome is recorded, reported and never retried`() {
        val h = EngineHarness()
        h.autoCompleteCalls = false
        h.startInside()
        h.carBluetooth(true)
        h.advanceSeconds(5)
        assertEquals(1, h.calls.size)
        h.send(Event.CallCompleted(h.now, CallOutcome.FAILED_SIM_UNAVAILABLE))
        assertEquals(CallOutcome.FAILED_SIM_UNAVAILABLE, h.state.lastCallOutcome)
        assertTrue(h.errors.any { it.reason == ErrorReason.CALL_FAILED })
        h.advanceSeconds(3600)
        assertEquals(1, h.calls.size)
    }

    // ---- 13. Process recreation -----------------------------------------------------------

    @Test
    fun `13 process recreation after a call restores monitoring without a duplicate call`() {
        val h = EngineHarness()
        h.autoCompleteCalls = false
        h.startInside()
        h.carBluetooth(true)
        h.advanceSeconds(5)
        assertEquals(1, h.calls.size)
        assertTrue("write-ahead flag persisted before the call", h.state.calling)

        // Process dies before the call result is recorded.
        val r = h.recreateProcess()
        assertTrue(r.state.monitoring)
        assertFalse(r.state.calling)
        assertEquals(CallOutcome.UNKNOWN_PROCESS_DIED, r.state.lastCallOutcome)

        // Re-delivered / overlapping events after restart must not call again.
        r.inVehicle(true)
        r.carBluetooth(false)
        r.carBluetooth(true)
        r.enter()
        r.advanceSeconds(600)
        assertEquals(0, r.calls.size)
    }

    @Test
    fun `13b pending trigger restored before its deadline fires exactly once`() {
        val h = EngineHarness()
        h.startInside()
        h.carBluetooth(true)
        h.advanceSeconds(2)
        val r = h.recreateProcess() // timers lost with the process
        r.advanceSeconds(2)
        assertEquals(0, r.calls.size)
        r.advanceSeconds(1)
        assertEquals(1, r.calls.size)
        r.advanceSeconds(60)
        assertEquals(1, r.calls.size)
    }

    @Test
    fun `13c pending trigger that expired while the process was dead is discarded`() {
        val h = EngineHarness()
        h.startInside()
        h.carBluetooth(true)
        h.advanceSeconds(2)
        val snapshot = h.state
        val r = EngineHarness(h.config, snapshot, h.now + 60_000)
        r.send(Event.ProcessRestored(r.now))
        r.advanceSeconds(60)
        assertEquals(0, r.calls.size)
        assertNull(r.state.pending)
    }

    @Test
    fun `13d monitoring state survives recreation and still triggers on a new arrival`() {
        val h = EngineHarness()
        h.startOutside()
        val r = h.recreateProcess()
        assertEquals(Phase.MONITORING_OUTSIDE, r.phase())
        r.drivingInCar()
        r.advanceSeconds(10)
        r.enter()
        assertEquals(1, r.calls.size)
    }

    // ---- Ordering / sync / re-arm / test mode -------------------------------------------

    @Test
    fun `out-of-order activity events are ignored`() {
        val h = EngineHarness()
        h.startInside()
        val t = h.now
        h.send(Event.VehicleActivity(t + 1_000, inVehicle = true))
        h.send(Event.VehicleActivity(t + 500, inVehicle = false)) // delivered late, older
        assertEquals(SignalState.ACTIVE, h.state.inVehicle)
        h.send(Event.CarBluetoothChanged(t + 2_000, connected = true))
        h.send(Event.CarBluetoothChanged(t + 1_500, connected = false)) // delivered late, older
        assertTrue(h.state.carBluetoothConnected)
        h.now = t + 2_000
        h.advanceSeconds(6)
        assertEquals(1, h.calls.size)
    }

    @Test
    fun `initial sync ENTER after registration never triggers Scenario B`() {
        val h = EngineHarness()
        h.start()
        h.advanceSeconds(1)
        h.drivingInCar() // before the geofence state is known
        h.enter() // within geofence sync window
        h.advanceSeconds(60)
        assertEquals(0, h.calls.size)
        assertEquals(GeofenceState.INSIDE, h.state.geofence)
    }

    @Test
    fun `geofence re-registration after reboot keeps inside state without a new call`() {
        val h = EngineHarness()
        h.startInside()
        h.carBluetooth(true)
        h.advanceSeconds(5)
        assertEquals(1, h.calls.size)
        h.advanceSeconds(3600)
        val r = h.recreateProcess()
        r.send(Event.GeofenceRegistered(r.now))
        r.send(Event.ActivityRegistered(r.now))
        r.advanceSeconds(2)
        r.enter() // sync ENTER from re-registration
        r.advanceSeconds(120)
        assertEquals(0, r.calls.size)
        assertEquals(GeofenceState.INSIDE, r.state.geofence)
    }

    @Test
    fun `flapping vehicle signal inside the re-arm quiet period does not call twice`() {
        val h = EngineHarness()
        h.startInside()
        h.carBluetooth(true)
        h.advanceSeconds(5)
        assertEquals(1, h.calls.size)
        h.carBluetooth(false)
        h.advanceSeconds(240) // past cooldown but within the 5 min quiet period
        h.carBluetooth(true)
        h.advanceSeconds(10)
        assertEquals(1, h.calls.size)
    }

    @Test
    fun `departure after parking re-arms once signals were quiet long enough`() {
        val h = EngineHarness()
        h.startOutside()
        h.drivingInCar()
        h.advanceSeconds(10)
        h.enter() // arrival call
        assertEquals(1, h.calls.size)
        h.advanceSeconds(60)
        h.carBluetooth(false) // parked
        h.inVehicle(false)
        h.advanceSeconds(8 * 3600) // overnight
        h.carBluetooth(true) // leaving in the morning
        h.advanceSeconds(5)
        assertEquals(2, h.calls.size)
        assertEquals(TriggerSource.CAR_BLUETOOTH, h.calls.last().source)
    }

    @Test
    fun `test mode never emits PlaceCall`() {
        val h = EngineHarness(config = EngineConfig(testMode = true))
        h.startOutside()
        h.drivingInCar()
        h.advanceSeconds(10)
        h.enter()
        assertEquals(0, h.calls.size)
        assertEquals(1, h.simulatedCalls.size)
        assertEquals(CallOutcome.SIMULATED, h.state.lastCallOutcome)
    }

    @Test
    fun `activity recognition disabled still calls at once on a car arrival`() {
        val h = EngineHarness(config = EngineConfig(activityRecognitionEnabled = false))
        h.startOutside()
        h.drivingInCar()
        h.advanceSeconds(10)
        h.enter()
        assertEquals(1, h.calls.size)
        assertEquals(TriggerSource.ENTER_WITH_CAR_BLUETOOTH, h.calls.single().source)
    }

    @Test
    fun `no car chosen never calls and never checks location`() {
        val h = EngineHarness(config = EngineConfig(carBluetoothEnabled = false))
        h.startInside()
        h.carBluetooth(true)
        h.inVehicle(true)
        h.advanceSeconds(60)
        h.exit()
        h.carBluetooth(false)
        h.carBluetooth(true)
        h.enter()
        h.advanceSeconds(60)
        assertEquals(0, h.calls.size)
        assertTrue(h.locationRequests.isEmpty())
    }

    @Test
    fun `stale timer token is ignored`() {
        val h = EngineHarness()
        h.startInside()
        h.carBluetooth(true)
        h.send(Event.TimerFired(h.now, token = 999))
        assertEquals(0, h.calls.size)
        assertEquals(Phase.PENDING_DELAYED_CALL, h.phase())
    }

    @Test
    fun `events while stopped never call`() {
        val h = EngineHarness()
        h.inVehicle(true)
        h.carBluetooth(true)
        h.enter()
        h.advanceSeconds(60)
        assertEquals(0, h.calls.size)
        assertTrue(h.locationRequests.isEmpty())
        assertEquals(Phase.STOPPED, h.phase())
    }

    // ---- car Bluetooth as a vehicle signal ----------------------------------------------

    @Test
    fun `bt1 already inside and car Bluetooth connects calls after 5 seconds`() {
        val h = EngineHarness()
        h.startInside()
        h.carBluetooth(true)
        assertTrue(WakeReason.CAR_BLUETOOTH in h.wakes)
        h.advance(4_999)
        assertEquals(0, h.calls.size)
        h.advance(1)
        assertEquals(1, h.calls.size)
        assertEquals(TriggerSource.CAR_BLUETOOTH, h.calls.single().source)
    }

    @Test
    fun `bt1b car Bluetooth works with every other signal turned off`() {
        val h = EngineHarness(config = EngineConfig(activityRecognitionEnabled = false))
        h.startInside()
        h.carBluetooth(true)
        h.advanceSeconds(5)
        assertEquals(1, h.calls.size)
    }

    @Test
    fun `bt2 entering while connected to the car calls at once without IN_VEHICLE`() {
        val h = EngineHarness()
        h.startOutside()
        h.carBluetooth(true)
        h.locationFix(distanceMeters = 8_000.0) // connected far from home
        h.inVehicle(false) // Activity Recognition missed the drive
        h.advanceSeconds(600) // driving home, connected the whole way
        assertEquals("connecting outside the geofence never calls", 0, h.calls.size)
        h.enter()
        assertEquals("no delay", 1, h.calls.size)
        assertEquals(TriggerSource.ENTER_WITH_CAR_BLUETOOTH, h.calls.single().source)
        assertTrue(h.timers.isEmpty())
        h.advanceSeconds(600)
        assertEquals("called once", 1, h.calls.size)
    }

    @Test
    fun `bt2b an ENTER whose fix is old still calls at once`() {
        val h = EngineHarness()
        h.startOutside()
        h.carBluetooth(true)
        h.locationFix(distanceMeters = 8_000.0)
        h.advanceSeconds(600)
        // Play services delivered the ENTER late: its time is that of a fix taken 2 minutes ago.
        h.send(Event.GeofenceTransition(h.now - 120_000, entered = true))
        assertEquals(1, h.calls.size)
        assertEquals(TriggerSource.ENTER_WITH_CAR_BLUETOOTH, h.calls.single().source)
    }

    @Test
    fun `bt3 car Bluetooth disconnecting during the delay cancels the call`() {
        val h = EngineHarness()
        h.startInside()
        h.carBluetooth(true)
        h.advanceSeconds(2)
        h.carBluetooth(false)
        h.advanceSeconds(60)
        assertEquals(0, h.calls.size)
    }

    @Test
    fun `bt6 reconnecting soon after the call does not call again, leaving later does`() {
        val h = EngineHarness()
        h.startOutside()
        h.carBluetooth(true)
        h.advanceSeconds(60)
        h.enter()
        h.advanceSeconds(5)
        assertEquals(1, h.calls.size) // arrival
        h.advanceSeconds(30)
        h.carBluetooth(false) // engine off
        h.advanceSeconds(60)
        h.carBluetooth(true) // moved the car within the quiet period
        h.advanceSeconds(10)
        assertEquals(1, h.calls.size)
        h.carBluetooth(false)
        h.advanceSeconds(8 * 3600) // overnight
        h.carBluetooth(true) // leaving in the morning
        h.advanceSeconds(5)
        assertEquals(2, h.calls.size)
        assertEquals(TriggerSource.CAR_BLUETOOTH, h.calls.last().source)
    }
}
