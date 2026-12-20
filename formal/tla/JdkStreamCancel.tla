------------------------- MODULE JdkStreamCancel ---------------------------
(***************************************************************************)
(* Cancellation protocol of `JdkWSClientEngine.sendForStream` together     *)
(* with `CancellablePublisherHandler`, `SerializedSubscription`,           *)
(* `BoundedBodyReader`, and `CancellableFuturePublisher` (`ws-client-jdk`).*)
(*                                                                         *)
(* Models BOTH Java 11 (`Java11 = TRUE`, where `sent.cancel(true)` fails   *)
(* `sent` without aborting the HTTP exchange, so `BodyHandler.apply` still *)
(* runs when headers arrive) AND Java 16+ (`Java11 = FALSE`, where         *)
(* `sent.cancel(true)` may abort the exchange before headers OR race them),*)
(* and BOTH acceptable (`2xx`) and non-acceptable (`503` slow error body   *)
(* read by `BoundedBodyReader`) responses.                                 *)
(***************************************************************************)
EXTENDS Naturals, TLC

CONSTANTS Java11, Acceptable, SlowErrorBody

(*--algorithm JdkStreamCancel
variables
  sentState = "Pending",        \* Pending | Response | Cancelled
  exchangeAborted = FALSE,      \* Java 16+ sendAsync.cancel aborted before headers
  handlerCancelled = FALSE,     \* CancellablePublisherHandler.cancelled
  handlerSubWrapped = FALSE,    \* CancellablePublisherHandler.activeSub set
  httpSubCreated = FALSE,       \* HttpClient invoked BodySubscriber.onSubscribe(s)
  httpSubCancelled = FALSE,     \* s.cancel() invoked on the HTTP subscription
  httpSubInCall = 0,            \* concurrent calls into s.request / s.cancel (RS 2.7)
  subCancelPending = FALSE,     \* SerializedSubscription.cancelled
  subCancelSent = FALSE,        \* SerializedSubscription.cancelSent
  subDemand = FALSE,            \* SerializedSubscription.demand > 0
  subDraining = FALSE,          \* SerializedSubscription.draining
  readerStarted = FALSE,        \* BoundedBodyReader started (non-acceptable)
  readerDone = FALSE,           \* BoundedBodyReader finished or cancelled
  publishedState = "Pending",   \* Pending | Ready | Failed
  relayCancelled = FALSE,       \* CancellableFuturePublisher.Relay.cancelled
  relayHasUpstream = FALSE,     \* Relay.upstream != null
  earlyCancelRan = FALSE;       \* earlyCancelled AtomicBoolean

fair process httpClient = "httpClient"
variables useCancelling = FALSE, cancelOnSub = FALSE;
begin
H1: \* response headers arrive (unless Java 16+ already aborted the exchange)
    if ~Java11 /\ sentState = "Cancelled" then
      either
        exchangeAborted := TRUE;
        goto HDone;
      or
        \* raced with sent.cancel(true): headers arrived anyway
        skip;
      end either;
    end if;
H2: \* BodyHandler.apply(responseInfo)
    if handlerCancelled then
      useCancelling := TRUE;
    end if;
H3: \* BodySubscriber.onSubscribe(httpSub)
    httpSubCreated := TRUE;
    if useCancelling then
      \* CancellingBodySubscriber immediately cancels httpSub
      httpSubInCall := httpSubInCall + 1;
      goto H3CancelEnd;
    else
      if handlerCancelled then
        cancelOnSub := TRUE;
      else
        handlerSubWrapped := TRUE;
      end if;
      if cancelOnSub then
        \* cancelled between apply and onSubscribe
        httpSubInCall := httpSubInCall + 1;
        goto H3CancelEnd;
      else
        goto H4;
      end if;
    end if;
H3CancelEnd:
    httpSubCancelled := TRUE;
    httpSubInCall := httpSubInCall - 1;
    goto HDone;
H4: \* HttpClient completes `sent` (on Java 11, no-op if sent was already cancelled)
    if sentState = "Pending" then
      sentState := "Response";
    else
      \* sent was cancelled concurrently (Java 11 or Java 16+ race)
      goto HDone;
    end if;
H5: \* sent.thenCompose runs
    if Acceptable then
      publishedState := "Ready";
      goto HDone;
    else
      \* BoundedBodyReader starts, requests from wrapped subscription, checks earlyCancelled
      readerStarted := TRUE;
      if earlyCancelRan then
        readerDone := TRUE;
        handlerCancelled := TRUE;
        subCancelPending := TRUE;
        subDemand := FALSE;
        goto HDone;
      elsif ~subCancelPending then
        subDemand := TRUE;
      end if;
    end if;
H6: \* BoundedBodyReader completes (cancelled by onEarlyCancel, or reads to end if not stalled)
    if SlowErrorBody then
      await readerDone;
      goto HDone;
    else
      either
        await readerDone;
        goto HDone;
      or
        readerDone := TRUE;
        handlerCancelled := TRUE;
        subCancelPending := TRUE;
        subDemand := FALSE;
        publishedState := "Ready";
        goto HDone;
      end either;
    end if;
HDone: skip;
end process;

\* SerializedSubscription drain loop (models serialized target.request / target.cancel)
fair process subDrain = "subDrain"
variables action = "none";
begin
S1: while TRUE do
      either
        await handlerSubWrapped /\ ~subDraining /\
              ((subCancelPending /\ ~subCancelSent) \/ (~subCancelPending /\ subDemand));
        subDraining := TRUE;
        if subCancelPending /\ ~subCancelSent then
          subCancelSent := TRUE;
          action := "cancel";
        else
          subDemand := FALSE;
          action := "request";
        end if;
        httpSubInCall := httpSubInCall + 1;
S2:     if action = "cancel" then
          httpSubCancelled := TRUE;
        end if;
        httpSubInCall := httpSubInCall - 1;
        subDraining := FALSE;
      or
        await pc["httpClient"] = "Done" /\ pc["downstream"] = "Done" /\
              ~(handlerSubWrapped /\ ((subCancelPending /\ ~subCancelSent) \/ (~subCancelPending /\ subDemand)));
        goto SDone;
      end either;
    end while;
SDone: skip;
end process;

fair process downstream = "downstream"
begin
D1: \* either publisher arrives before cancel, or downstream cancels early
    either
      await publishedState = "Ready";
      if ~relayCancelled then
        relayHasUpstream := TRUE;
        if Acceptable /\ ~subCancelPending then
          subDemand := TRUE;
        end if;
      else
        \* cancelled before inner.onSubscribe: cancel upstream immediately
        if Acceptable /\ handlerSubWrapped then
          subCancelPending := TRUE;
          subDemand := FALSE;
        end if;
        goto DDone;
      end if;
    or
      skip;
    end either;
D2a: \* downstream cancels: Relay sets cancelled and decides upstream vs onEarlyCancel
    relayCancelled := TRUE;
    if relayHasUpstream then
      if Acceptable /\ handlerSubWrapped then
        subCancelPending := TRUE;
        subDemand := FALSE;
      end if;
      goto DDone;
    else
      earlyCancelRan := TRUE;
    end if;
D2b: \* onEarlyCancel step 1: handler.cancel()
    handlerCancelled := TRUE;
    if handlerSubWrapped then
      subCancelPending := TRUE;
      subDemand := FALSE;
    end if;
D2c: \* onEarlyCancel step 2: sent.cancel(true)
    if sentState = "Pending" then
      sentState := "Cancelled";
    end if;
D2d: \* onEarlyCancel step 3: activeErrorReader.cancel(true)
    if readerStarted then
      readerDone := TRUE;
    end if;
DDone: skip;
end process;

end algorithm; *)
\* BEGIN TRANSLATION
\* END TRANSLATION

Finished == \A self \in ProcSet : pc[self] = "Done"

\* Every HTTP body subscription created for a cancelled stream MUST be cancelled
NoConnectionLeak == (Finished /\ relayCancelled /\ httpSubCreated) => httpSubCancelled

\* On Java 16+, a cancelled stream either aborts before headers or cancels the body subscription
NoJava16Leak == (Finished /\ ~Java11 /\ relayCancelled) => (exchangeAborted \/ httpSubCancelled)

\* Reactive Streams 2.7: target.request and target.cancel never overlap on the HTTP subscription
SerializedHttpSub == httpSubInCall <= 1

\* Liveness: every execution finishes cleanly
AllDone == <>Finished
=============================================================================
