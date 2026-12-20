----------------------- MODULE CallPreflightHandover -----------------------
(***************************************************************************)
(* The preflight hand-over of `CallFiber` (`CallRunner.scala`,             *)
(* `ws-client-core`): `RunPreflight` (neutral / Akka / Pekko) and          *)
(* `NativeCallLeaf` with a `DiscardableCallRun` (ZIO on `CallRunner`).     *)
(*                                                                         *)
(* Three threads:                                                          *)
(*   - `preflight`: completes `run.result` with a single-shot stream (or   *)
(*     an error), claims `Suspension.complete`, and discards the stream if *)
(*     it lost the CAS to `cancel()` or if `ec.execute` rejects;           *)
(*   - `loop`: runs on `ec` once resumed; `PreflightMapFrame` runs `f`     *)
(*     without checking `cancelRequested` on `Ok`, and discards the stream *)
(*     if `f` throws;                                                      *)
(*   - `canceller`: sets `cancelRequested` and claims `Suspension.cancel`  *)
(*     at any moment.                                                      *)
(*                                                                         *)
(* Every label is one atomic step of the implementation.                   *)
(***************************************************************************)
EXTENDS Naturals, TLC

CONSTANTS EcRejects, MapThrows, WithCancel

(*--algorithm CallPreflightHandover
variables
  cancelRequested = FALSE,         \* @volatile CallFiber.cancelRequested
  suspState = "Open",              \* Suspension.state: Open | Completed | Cancelled
  preflightOutcome = "Pending",    \* run.result: Pending | Stream | Error | Cancelled
  streamCreated = FALSE,           \* the preflight produced a single-shot stream
  streamDiscarded = FALSE,         \* discardPreflighted / DiscardableCallRun.discard ran
  resumeQueued = FALSE,            \* a loop runnable was submitted to ec
  resumeSignal = "None",           \* None | Ok | Err | Stop
  delivered = FALSE,               \* f(stream) reached the caller
  callDone = FALSE,                \* CallFiber.promise completed
  resumedCount = 0;                \* how many times Suspension transitioned from Open

fair process preflight = "preflight"
begin
P1: either
      if preflightOutcome = "Pending" then
        preflightOutcome := "Stream";
        streamCreated := TRUE;
      end if;
    or
      if preflightOutcome = "Pending" then
        preflightOutcome := "Error";
      end if;
    end either;
P2: \* run.result.onComplete -> suspension.complete(signal, discard)
    if suspState = "Open" then
      suspState := "Completed";
      resumedCount := resumedCount + 1;
      if EcRejects then
        either
          \* ec.execute accepted
          resumeQueued := TRUE;
          resumeSignal := IF preflightOutcome = "Stream" THEN "Ok" ELSE "Err";
        or
          \* ec.execute rejected: onRejected() discards the stream
          if preflightOutcome = "Stream" then
            streamDiscarded := TRUE;
          end if;
          callDone := TRUE;
        end either;
      else
        resumeQueued := TRUE;
        resumeSignal := IF preflightOutcome = "Stream" THEN "Ok" ELSE "Err";
      end if;
    else
      \* lost the CAS to Cancelled: discard immediately
      if preflightOutcome = "Stream" then
        streamDiscarded := TRUE;
      end if;
    end if;
end process;

fair process loop = "loop"
begin
L1: await resumeQueued \/ callDone;
    if callDone then
      goto LDone;
    end if;
L2: if resumeSignal = "Ok" then
      \* PreflightMapFrame runs on Ok without checking cancelRequested
      if MapThrows then
        either
          delivered := TRUE;
          callDone := TRUE;
        or
          \* f(stream) threw: PreflightMapFrame discards before RecoverFrame
          streamDiscarded := TRUE;
          callDone := TRUE;
        end either;
      else
        delivered := TRUE;
        callDone := TRUE;
      end if;
    elsif resumeSignal = "Err" then
      callDone := TRUE;
    else
      \* Stop: unwind with RunCancelled
      callDone := TRUE;
    end if;
LDone: skip;
end process;

fair process canceller \in IF WithCancel THEN {"canceller"} ELSE {}
begin
K1: cancelRequested := TRUE;
K2: \* suspension.cancel()
    if suspState = "Open" then
      suspState := "Cancelled";
      resumedCount := resumedCount + 1;
      if preflightOutcome = "Pending" then
        preflightOutcome := "Cancelled";
      end if;
      resumeQueued := TRUE;
      resumeSignal := "Stop";
    end if;
end process;

end algorithm; *)
\* BEGIN TRANSLATION
\* END TRANSLATION

Finished == \A self \in ProcSet : pc[self] = "Done"

\* Suspension is claimed at most once
ResumedOnce == resumedCount <= 1

\* Every created stream that did not reach the caller is discarded
NoLeak == (Finished /\ streamCreated /\ ~delivered) => streamDiscarded

\* A stream delivered to the caller is never discarded
NoFalseDiscard == delivered => ~streamDiscarded

\* Every run terminates and completes its promise
AllDone == <>(Finished /\ callDone)
=============================================================================
