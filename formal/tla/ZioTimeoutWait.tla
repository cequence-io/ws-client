-------------------------- MODULE ZioTimeoutWait --------------------------
(* ZioCallCompiler.awaitWithin. The owner forks an interruptible timer and
   watcher under a mask, restores its caller's interruptibility for the
   promise wait, then interrupts and awaits each helper in its finalizer.
   The surrounding timeout owns the upstream fiber. This model covers the
   two helpers only. A helper may deliver its signal at any point after
   its fork, even before the other helper has started. *)
EXTENDS TLC
CONSTANTS CallerInterruptible, defaultInitValue
Helpers == {"timer", "watcher"}

(*--algorithm ZioTimeoutWait
variables live = {}, decision = "open", cancelRequested = FALSE,
          returned = FALSE;

fair process owner = "owner"
begin
ForkTimer: live := live \cup {"timer"};
ForkWatcher: live := live \cup {"watcher"};
Wait: await decision # "open" \/ (CallerInterruptible /\ cancelRequested);
StopTimer: live := live \ {"timer"};
StopWatcher: live := live \ {"watcher"};
Return: returned := TRUE;
end process;

fair process helper \in Helpers
begin
Signal: either
          await self \in live;
          if decision = "open" then decision := self; end if;
          live := live \ {self};
        or
          await returned;
        end either;
end process;

fair process caller = "caller"
begin
Cancel: either cancelRequested := TRUE; or skip; end either;
end process;
end algorithm; *)
\* BEGIN TRANSLATION
\* END TRANSLATION

NoOrphan == returned => live = {}
WaitSettled == returned => decision \in Helpers \/ (CallerInterruptible /\ cancelRequested)
\* A later timer or watcher signal cannot overwrite the first decision.
FirstDecisionWins == [][decision # "open" => decision' = decision]_decision
Returns == <>returned
=============================================================================
