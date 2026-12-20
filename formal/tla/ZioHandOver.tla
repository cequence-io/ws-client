--------------------------- MODULE ZioHandOver -----------------------------
(***************************************************************************)
(* `ZioHandOver` (`ZioHandOver.scala`, `ws-client-zio`) together with      *)
(* `ZioCallCompiler.runPreflightMap` (covering `SourceLeaf` and neutral    *)
(* streams) and `ZioBridges.preflightTask`.                                *)
(*                                                                         *)
(* Models:                                                                 *)
(*   - a producer that separates deciding to succeed (`decided = TRUE` in  *)
(*     `SourceCompiler.startPreflight`) from completing `run.result`;      *)
(*   - the calling fiber entering `uninterruptibleMask`, running           *)
(*     `restore(acquire)` with `onInterrupt` (calling `run.cancel()` AND   *)
(*     attaching `run.result.foreach(discard)`), running `f` inside the    *)
(*     mask with `onError` discard, then executing the atomic last         *)
(*     `ZIO.succeed` that inspects ONLY ZIO's own `interruptedCause`       *)
(*     FiberRef (ignoring unrelated `userRefInterrupt`) immediately before *)
(*     ZIO's `UpdateRuntimeFlags` region exit applies `zioInterrupt`;      *)
(*   - an asynchronous interrupter that may interrupt the fiber at any     *)
(*     point.                                                              *)
(***************************************************************************)
EXTENDS TLC

CONSTANTS CallerUninterruptible, CallerMasksNext, UserRefHasInterrupt, MapThrows

(*--algorithm ZioHandOver
variables
  zioInterrupt = FALSE,              \* ZIO's internal FiberRef.interruptedCause
  userRefInterrupt = UserRefHasInterrupt, \* unrelated user FiberRef[Cause]
  masked = FALSE,                    \* inside uninterruptibleMask
  preflightStarted = FALSE,          \* startPreflightFor / preflightFiber started
  preflightState = "Pending",        \* Pending | Decided | Delivered | Cancelled
  resourceOpen = FALSE,              \* underlying stream/HTTP request acquired
  resourceReleased = FALSE,          \* discarded or cancelled
  abandonListener = FALSE,           \* run.result.foreach(discard) registered
  callerReceived = FALSE,            \* caller's next step received the value
  fiberExited = FALSE;

fair process producer = "producer"
begin
Pr1: either
       await preflightStarted;
       if preflightState = "Pending" then
         preflightState := "Decided";
         resourceOpen := TRUE;
       end if;
     or
       await fiberExited;
       goto PrDone;
     end either;
Pr2: if preflightState = "Decided" then
       preflightState := "Delivered";
       if abandonListener then
         resourceReleased := TRUE;
       end if;
     end if;
PrDone: skip;
end process;

fair process fiber = "fiber"
variables pending = FALSE;
begin
F1: if ~CallerUninterruptible /\ zioInterrupt then
      fiberExited := TRUE;
      goto FDone;
    end if;
F2: masked := TRUE;
    preflightStarted := TRUE;
F3: \* restore(ZIO.fromFuture(_ => run.result)) with onInterrupt
    either
      await preflightState = "Delivered";
      goto F4;
    or
      await ~CallerUninterruptible /\ zioInterrupt;
      goto F3Cancel;
    end either;
F3Cancel:
    if preflightState = "Pending" then
      preflightState := "Cancelled";
    end if;
F3Discard:
    \* attach listener so a Decided-but-not-yet-Delivered future is discarded too
    abandonListener := TRUE;
    if preflightState = "Delivered" then
      resourceReleased := TRUE;
    end if;
    masked := FALSE;
    fiberExited := TRUE;
    goto FDone;
F4: \* ZIO.attempt(f(value)).onError(_ => discard(value)) inside uninterruptibleMask
    if MapThrows then
      either
        skip;
      or
        resourceReleased := TRUE;
        masked := FALSE;
        fiberExited := TRUE;
        goto FDone;
      end either;
    end if;
F5: \* atomic ZIO.succeed + UpdateRuntimeFlags exit (no inbox drain in between)
    if CallerUninterruptible then
      masked := FALSE;
      callerReceived := TRUE;
      fiberExited := TRUE;
    else
      pending := zioInterrupt;
      if pending then
        resourceReleased := TRUE;
      end if;
      masked := FALSE;
      \* `.map(identity)` after `uninterruptibleMask` stops ZIO 2's `ignoreFlagsUpdate`
      \* from eliding the interrupt check when the caller's next frame masks interruption
      if zioInterrupt /\ (~CallerMasksNext \/ TRUE) then
        fiberExited := TRUE;
      else
        callerReceived := TRUE;
        fiberExited := TRUE;
      end if;
    end if;
FDone: skip;
end process;

fair process interrupter = "interrupter"
begin
I1: either
      zioInterrupt := TRUE;
    or
      skip;
    end either;
end process;

end algorithm; *)
\* BEGIN TRANSLATION
\* END TRANSLATION

Finished == \A self \in ProcSet : pc[self] = "Done"

\* No acquired resource is ever dropped without reaching the caller
NoLeak == (Finished /\ resourceOpen /\ ~callerReceived) => resourceReleased

\* A resource delivered to an uninterrupted caller is never discarded
NoFalseDiscard == callerReceived => ~resourceReleased

\* Every execution completes cleanly
AllDone == <>(Finished /\ fiberExited)
=============================================================================
