package com.gatekeeper.app.core

/**
 * Deterministic trigger state machine.
 *
 * `reduce` is a pure function: given the persisted state, an event and the current
 * configuration it returns the next state plus the side effects to execute. The runtime
 * persists the returned state (synchronously) *before* executing effects, which gives
 * write-ahead semantics for calls: if the process dies after a PlaceCall effect was
 * emitted, the restored state already says a call was attempted and it is never retried.
 */
object TriggerEngine {

    fun reduce(state: EngineState, event: Event, config: EngineConfig): Result {
        val r = Reducer(state, config, event.at)
        r.handle(event)
        return Result(r.s, r.effects.toList())
    }

    private class Reducer(var s: EngineState, val config: EngineConfig, val now: Long) {
        val effects = mutableListOf<Effect>()

        fun log(category: LogCategory, message: String) {
            effects += Effect.Log(category, message)
        }

        fun handle(event: Event) {
            if (isStale(event)) {
                log(LogCategory.SYSTEM, "Ignored out-of-order ${event::class.simpleName} (older than last processed event)")
                return
            }
            when (event) {
                is Event.StartMonitoring -> onStart(event)
                is Event.StopMonitoring -> onStop(event)
                is Event.GeofenceRegistered -> onGeofenceRegistered()
                is Event.ActivityRegistered -> {
                    // A fresh registration has no knowledge of the current activity; any previous value may be stale.
                    s = s.copy(activityRegisteredAt = now, inVehicle = SignalState.UNKNOWN, inVehicleAt = now)
                    log(LogCategory.VEHICLE, "Activity Recognition registered")
                }
                is Event.GeofenceTransition -> onGeofence(event)
                is Event.VehicleActivity -> onVehicle(event)
                is Event.CarBluetoothChanged -> onBluetooth(event)
                is Event.TimerFired -> onTimer(event)
                is Event.PrerequisitesChanged -> onPrerequisites(event.prerequisites)
                is Event.CallCompleted -> onCallCompleted(event)
                is Event.ProcessRestored -> onRestored()
                is Event.LocationFix -> onLocationFix(event)
            }
        }

        // ---- ordering ---------------------------------------------------------------

        private fun sourceOf(event: Event): EventSource? = when (event) {
            is Event.GeofenceTransition -> EventSource.GEOFENCE
            is Event.VehicleActivity -> EventSource.VEHICLE
            is Event.CarBluetoothChanged -> EventSource.BLUETOOTH
            else -> null
        }

        /** Per-source monotonic ordering: an event older than the last processed one of its source is stale. */
        private fun isStale(event: Event): Boolean {
            val source = sourceOf(event) ?: return false
            val last = s.lastEventAt[source] ?: return false
            return event.at < last
        }

        private fun markSource(event: Event) {
            val source = sourceOf(event) ?: return
            s = s.copy(lastEventAt = s.lastEventAt + (source to event.at))
        }

        // ---- lifecycle --------------------------------------------------------------

        private fun onStart(e: Event.StartMonitoring) {
            if (s.monitoring) {
                log(LogCategory.SYSTEM, "Start ignored: already monitoring")
                return
            }
            s = s.copy(
                monitoring = true,
                geofence = GeofenceState.UNKNOWN,
                geofenceAt = now,
                inVehicle = SignalState.UNKNOWN,
                inVehicleAt = now,
                armed = true,
                allSignalsInactiveSince = null,
                pending = null,
                locationCheckToken = null,
                calling = false,
                prerequisites = e.prerequisites,
                lastEventAt = emptyMap(),
            )
            log(LogCategory.SYSTEM, "Monitoring started")
            if (!e.prerequisites.ok) {
                log(LogCategory.ERROR, "Monitoring started with unmet prerequisites: ${e.prerequisites.firstProblem()}")
            }
        }

        private fun onStop(e: Event.StopMonitoring) {
            if (!s.monitoring) return
            cancelPending("monitoring stopped")
            s = s.copy(monitoring = false, geofence = GeofenceState.UNKNOWN, calling = false, locationCheckToken = null)
            effects += Effect.ReleaseWindow
            log(LogCategory.SYSTEM, "Monitoring stopped (${e.reason})")
        }

        private fun onGeofenceRegistered() {
            s = s.copy(geofenceRegisteredAt = now)
            log(LogCategory.GEOFENCE, "Geofence registered")
        }

        private fun onRestored() {
            if (s.calling) {
                s = s.copy(calling = false, lastCallOutcome = CallOutcome.UNKNOWN_PROCESS_DIED)
                log(LogCategory.CALL, "Process restarted during a call attempt; result unknown, not retrying")
            }
            if (s.locationCheckToken != null) {
                // The fix request died with the process; the answer will never come.
                s = s.copy(locationCheckToken = null)
                log(LogCategory.LOCATION, "Location check lost when the process restarted: no call")
            }
            val p = s.pending ?: return
            if (!s.monitoring) {
                cancelPending("restored while stopped")
                return
            }
            when {
                now > p.deadline + config.staleTimerGraceMs -> cancelPending("pending trigger expired while the process was dead")
                now >= p.deadline -> {
                    log(LogCategory.TRIGGER, "Restored pending trigger is due; revalidating")
                    fire(p)
                }
                else -> {
                    effects += Effect.ScheduleTimer(p.token, p.deadline)
                    effects += Effect.WakeWindow(WakeReason.PENDING_TRIGGER)
                    log(LogCategory.TRIGGER, "Restored pending trigger (${p.source})")
                }
            }
        }

        // ---- geofence ---------------------------------------------------------------

        private fun onGeofence(e: Event.GeofenceTransition) {
            markSource(e)
            if (!s.monitoring) return
            val tag = if (e.simulated) " [simulated]" else ""
            val initialSync = e.at <= s.geofenceRegisteredAt + config.initialSyncWindowMs
            if (e.entered) {
                if (s.geofence == GeofenceState.INSIDE) {
                    log(LogCategory.GEOFENCE, "Duplicate ENTER ignored$tag")
                    return
                }
                s = s.copy(
                    geofence = GeofenceState.INSIDE,
                    geofenceAt = e.at,
                    sessionId = s.sessionId + 1,
                    armed = true,
                    allSignalsInactiveSince = if (s.carSignalActive(config)) null else s.allSignalsInactiveSince,
                )
                if (initialSync) {
                    // Geofence (re)registration reports the current state; it is not an arrival. Vehicle
                    // state from before the registration (e.g. before a reboot) may be stale, so never
                    // fire Scenario B from it.
                    log(LogCategory.GEOFENCE, "Initial state: inside geofence$tag (no arrival trigger)")
                    return
                }
                log(LogCategory.GEOFENCE, "ENTER geofence$tag")
                onGenuineEnter()
            } else {
                if (s.geofence == GeofenceState.OUTSIDE) {
                    log(LogCategory.GEOFENCE, "Duplicate EXIT ignored$tag")
                    return
                }
                cancelPending("exited geofence")
                s = s.copy(geofence = GeofenceState.OUTSIDE, geofenceAt = e.at, armed = true)
                effects += Effect.ReleaseWindow
                log(LogCategory.GEOFENCE, if (initialSync) "Initial state: outside geofence$tag" else "EXIT geofence$tag")
            }
        }

        private fun onGenuineEnter() {
            if (s.carSignalActive(config)) {
                confirmArrival(TriggerSource.ENTER_WITH_CAR_BLUETOOTH)
            } else {
                // A later car Bluetooth connection while inside still calls (the manifest receiver wakes us).
                val note = if (s.inVehicleActive(config)) " (in vehicle, but that alone never calls)" else ""
                log(LogCategory.TRIGGER, "Entered without car Bluetooth$note: waiting")
            }
        }

        /**
         * An arrival that car Bluetooth confirms. Being IN_VEHICLE as well lets it call at once; otherwise it takes
         * the delayed, revalidated path.
         */
        private fun confirmArrival(source: TriggerSource) {
            s = s.copy(allSignalsInactiveSince = null)
            when {
                s.pending != null -> log(LogCategory.TRIGGER, "$source merged into pending trigger")
                s.inVehicleActive(config) && config.immediateTriggerEnabled -> attemptCall(TriggerSource.ENTER_WHILE_IN_VEHICLE)
                s.inVehicleActive(config) -> scheduleDelayed(TriggerSource.ENTER_WHILE_IN_VEHICLE_DELAYED)
                else -> scheduleDelayed(source)
            }
        }

        // ---- vehicle signals ----------------------------------------------------------

        private fun onVehicle(e: Event.VehicleActivity) {
            markSource(e)
            val tag = if (e.simulated) " [simulated]" else ""
            val next = if (e.inVehicle) SignalState.ACTIVE else SignalState.INACTIVE
            val prev = s.inVehicle
            if (prev == next) {
                log(LogCategory.VEHICLE, "Duplicate IN_VEHICLE ${if (e.inVehicle) "ENTER" else "EXIT"} ignored$tag")
                return
            }
            s = s.copy(inVehicle = next, inVehicleAt = e.at)
            log(LogCategory.VEHICLE, "IN_VEHICLE ${if (e.inVehicle) "ENTER" else "EXIT"}$tag")
            // IN_VEHICLE never schedules a call by itself: Activity Recognition reports it for a phone carried
            // around at home. It is only read when car Bluetooth confirms an arrival.
            if (e.inVehicle && config.activityRecognitionEnabled && s.monitoring && s.geofence == GeofenceState.INSIDE) {
                log(LogCategory.VEHICLE, "IN_VEHICLE alone does not call: waiting for car Bluetooth")
            }
        }

        private fun onBluetooth(e: Event.CarBluetoothChanged) {
            markSource(e)
            val tag = if (e.simulated) " [simulated]" else ""
            if (s.carBluetoothConnected == e.connected) return
            val wasActive = s.carSignalActive(config)
            s = s.copy(carBluetoothConnected = e.connected, carBluetoothAt = e.at)
            log(LogCategory.BLUETOOTH, "Car Bluetooth ${if (e.connected) "connected" else "disconnected"}$tag")
            if (!s.monitoring) return
            if (!e.connected) {
                if (s.locationCheckToken != null) {
                    s = s.copy(locationCheckToken = null)
                    log(LogCategory.LOCATION, "Car disconnected before the location check finished: no call")
                }
                onPossibleFallingEdge(wasActive)
            } else if (!config.carBluetoothEnabled) {
                return
            } else if (s.geofence == GeofenceState.INSIDE) {
                // A connect broadcast is always a fresh connection (the state is cleared on reboot and car change).
                onRisingEdge(TriggerSource.CAR_BLUETOOTH, WakeReason.CAR_BLUETOOTH)
            } else {
                requestLocationCheck()
            }
        }

        /**
         * The car connected while the geofence says outside (or does not know yet). Geofence transitions can be
         * wrong (an EXIT reported while still parked at home), so ask for one fresh location fix instead of
         * trusting that state. The answer arrives as [Event.LocationFix].
         */
        private fun requestLocationCheck() {
            s = s.copy(allSignalsInactiveSince = null)
            val token = s.nextToken
            s = s.copy(locationCheckToken = token, nextToken = token + 1)
            // The decision window keeps the process alive for the fix, the delay and the call.
            effects += Effect.WakeWindow(WakeReason.CAR_BLUETOOTH)
            effects += Effect.RequestLocationFix(token)
            log(LogCategory.LOCATION, "Car connected while the geofence says ${s.geofence.name.lowercase()}: checking location")
        }

        private fun onLocationFix(e: Event.LocationFix) {
            if (s.locationCheckToken != e.token) {
                log(LogCategory.LOCATION, "Stale location fix ignored")
                return
            }
            s = s.copy(locationCheckToken = null)
            if (!s.monitoring) return
            val distance = e.distanceMeters
            val accuracy = e.accuracyMeters
            val where = if (distance == null) "" else " (${distance.toInt()} m from parking, accuracy ${accuracy?.let { "±${it.toInt()} m" } ?: "unknown"})"
            val reason = when {
                s.geofence == GeofenceState.INSIDE -> "geofence already reports inside"
                !s.carSignalActive(config) -> "car no longer connected"
                distance == null -> "no location fix"
                accuracy == null -> "location has no accuracy estimate"
                // The whole uncertainty circle must fit inside the geofence, so a vague fix can never call.
                distance + accuracy > config.radiusMeters -> "not clearly at the parking spot"
                else -> null
            }
            if (reason != null) {
                log(LogCategory.LOCATION, "Location check: $reason$where: no call")
                return
            }
            log(LogCategory.LOCATION, "Location check: at the parking spot$where: treating as inside")
            // Correct the false EXIT: a new inside-session, exactly as a geofence ENTER would start.
            s = s.copy(
                geofence = GeofenceState.INSIDE,
                geofenceAt = now,
                sessionId = s.sessionId + 1,
                armed = true,
            )
            scheduleDelayed(TriggerSource.CAR_BLUETOOTH_LOCATION_CONFIRMED)
        }

        private fun onRisingEdge(source: TriggerSource, wake: WakeReason?) {
            val inactiveSince = s.allSignalsInactiveSince
            s = s.copy(allSignalsInactiveSince = null)
            if (s.geofence != GeofenceState.INSIDE) return
            if (s.pending != null) {
                log(LogCategory.TRIGGER, "$source while a trigger is already pending: merged (no duplicate)")
                return
            }
            if (!s.armed) {
                if (inactiveSince != null && now - inactiveSince >= config.rearmQuietMs) {
                    s = s.copy(armed = true)
                    log(LogCategory.TRIGGER, "Re-armed: vehicle signals were inactive for ${(now - inactiveSince) / 1000}s")
                } else {
                    record(source, "suppressed: already called for this episode")
                    log(LogCategory.TRIGGER, "$source suppressed: a call was already made for this arrival/departure")
                    return
                }
            }
            if (wake != null) effects += Effect.WakeWindow(wake)
            scheduleDelayed(source)
        }

        private fun onPossibleFallingEdge(wasActive: Boolean) {
            if (!wasActive || s.carSignalActive(config)) return
            s = s.copy(allSignalsInactiveSince = now)
            cancelPending("vehicle signal no longer active")
        }

        // ---- triggers -------------------------------------------------------------------

        private fun scheduleDelayed(source: TriggerSource) {
            if (s.pending != null) {
                log(LogCategory.TRIGGER, "$source merged into pending trigger")
                return
            }
            if (!s.armed) {
                record(source, "suppressed: already called for this episode")
                return
            }
            if (s.inCooldown(config, now)) {
                record(source, "suppressed: cooldown")
                log(LogCategory.TRIGGER, "$source suppressed: cooldown active")
                return
            }
            val problem = s.prerequisites.firstProblem()
            if (problem != null) {
                record(source, "blocked: $problem")
                effects += Effect.ReportError(problem, "Trigger $source blocked")
                log(LogCategory.ERROR, "$source blocked: $problem")
                return
            }
            val p = PendingTrigger(
                token = s.nextToken,
                createdAt = now,
                deadline = now + config.delayMs,
                source = source,
                sessionId = s.sessionId,
            )
            s = s.copy(pending = p, nextToken = s.nextToken + 1)
            effects += Effect.ScheduleTimer(p.token, p.deadline)
            effects += Effect.WakeWindow(WakeReason.PENDING_TRIGGER)
            record(source, "pending ${config.delayMs / 1000}s revalidation")
            log(LogCategory.TRIGGER, "$source: call scheduled in ${config.delayMs / 1000}s (revalidate first)")
        }

        private fun onTimer(e: Event.TimerFired) {
            val p = s.pending
            if (p == null || p.token != e.token) {
                log(LogCategory.TRIGGER, "Stale timer ${e.token} ignored")
                return
            }
            fire(p)
        }

        private fun fire(p: PendingTrigger) {
            val reason = when {
                !s.monitoring -> "monitoring stopped"
                s.geofence != GeofenceState.INSIDE -> "no longer inside geofence"
                s.sessionId != p.sessionId -> "geofence session changed"
                !s.carSignalActive(config) -> "car Bluetooth is not connected"
                else -> null
            }
            if (reason != null) {
                cancelPending("revalidation failed: $reason")
                return
            }
            s = s.copy(pending = null)
            attemptCall(p.source)
        }

        private fun attemptCall(source: TriggerSource) {
            val p = s.pending
            if (p != null) {
                effects += Effect.CancelTimer(p.token)
                s = s.copy(pending = null)
            }
            val blocked = when {
                !s.monitoring -> "monitoring stopped"
                s.calling -> "a call is already in progress"
                !s.armed -> "already called for this episode"
                s.inCooldown(config, now) -> "cooldown active"
                else -> null
            }
            if (blocked != null) {
                record(source, "suppressed: $blocked")
                log(LogCategory.TRIGGER, "$source suppressed: $blocked")
                return
            }
            val problem = s.prerequisites.firstProblem()
            if (problem != null) {
                record(source, "blocked: $problem")
                effects += Effect.ReportError(problem, "Gate call not placed")
                log(LogCategory.ERROR, "Gate call not placed: $problem")
                return
            }
            s = s.copy(calling = true, lastCallAt = now, armed = false)
            if (config.testMode) {
                record(source, "simulated call (test mode)")
                effects += Effect.SimulateCall(s.sessionId, source)
                log(LogCategory.TEST, "TEST MODE: would call the gate now ($source)")
            } else {
                record(source, "calling")
                effects += Effect.PlaceCall(s.sessionId, source)
                log(LogCategory.CALL, "Placing gate call ($source)")
            }
        }

        private fun onCallCompleted(e: Event.CallCompleted) {
            if (!s.calling) {
                log(LogCategory.CALL, "Call result ${e.outcome} arrived with no call in progress")
            }
            s = s.copy(calling = false, lastCallOutcome = e.outcome)
            log(LogCategory.CALL, "Call result: ${e.outcome}")
            if (e.outcome != CallOutcome.INITIATED && e.outcome != CallOutcome.SIMULATED) {
                effects += Effect.ReportError(ErrorReason.CALL_FAILED, e.outcome.name)
            }
        }

        private fun onPrerequisites(p: Prerequisites) {
            val before = s.prerequisites
            s = s.copy(prerequisites = p)
            if (before != p) log(LogCategory.SYSTEM, "Prerequisites: ${p.firstProblem() ?: "all OK"}")
            val problem = p.firstProblem()
            if (problem != null && s.pending != null) {
                cancelPending("prerequisite lost: $problem")
                effects += Effect.ReportError(problem, "Pending gate call cancelled")
            }
        }

        // ---- helpers ------------------------------------------------------------------------

        private fun cancelPending(reason: String) {
            val p = s.pending ?: return
            effects += Effect.CancelTimer(p.token)
            s = s.copy(pending = null)
            record(p.source, "cancelled: $reason")
            log(LogCategory.TRIGGER, "Pending trigger cancelled: $reason")
        }

        private fun record(source: TriggerSource, decision: String) {
            s = s.copy(lastTrigger = TriggerRecord(now, source, decision))
        }
    }
}
