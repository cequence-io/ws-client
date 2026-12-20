package io.cequence.wsclient.stream.impl

import io.cequence.wsclient.stream.{AsyncCall, AsyncStream, CallRun}

import scala.concurrent.Future

/**
 * A native leaf (a `NativeStream`) whose backend can preflight a stream itself - so the
 * preflighted stream stays native (no bridge for a consumer of that backend) instead of
 * becoming a run of the neutral interpreter. `AsyncStream.preflight` delegates to the leaf of
 * a stream that has one.
 *
 * Obligations: `preflight` never throws (a failed future instead), compiles `stream` - whose
 * leaf this is - whole with its backend's compiler, starts that run at once on the leaf's own
 * runtime, and keeps `AsyncStream.preflight`'s contract: the future completes at the first
 * element or the empty completion and fails if the run fails before; the returned stream
 * replays that element and continues the same run - once ([[NativePreflight.singleRunOnly]]
 * for any further run) - and holds the run open until it is run.
 */
private[wsclient] trait NativePreflight {
  def preflight[A](stream: AsyncStream[A]): Future[AsyncStream[A]]

  /**
   * `preflight` as a call (`AsyncStream.preflightCall`): per run, the same as `preflight`. A
   * backend overrides it with a call that is native to it, interrupted - before it completed -
   * with the fiber that runs it: the request is aborted and nothing is held. The default is a
   * `Future` leaf.
   */
  def preflightCall[A](stream: AsyncStream[A]): AsyncCall[AsyncStream[A]] =
    AsyncCall.future(preflight(stream))

  /**
   * `preflightCall` with `f` applied to the stream, and a failure recovered
   * (`AsyncStream.preflightCallMap`). The default suits a backend whose calls run on the
   * neutral interpreter (no cancel is looked at in a `map` or a recovery that passes a value
   * on); one whose fibers can be interrupted between two steps overrides it, to do both before
   * the stream is handed over.
   */
  def preflightCallMap[A, B](
    stream: AsyncStream[A],
    f: AsyncStream[A] => B,
    recovery: PartialFunction[Throwable, AsyncCall[B]]
  ): AsyncCall[B] =
    preflightCall(stream).map(f).recoverWith(recovery)

  /**
   * Releases this leaf directly if it represents a preflighted stream nobody will consume
   * (avoiding a neutral bridge round-trip). Returns `true` if handled, `false` to fall back to
   * running and cancelling the stream.
   */
  def discardPreflighted(): Boolean = false
}

/**
 * A [[NativePreflight]] whose preflight runs as a cancellable `Future` (Akka / Pekko):
 * `RunPreflight` drives it through the active call interpreter (`CallRunner` with no bridge,
 * `ZioCallCompiler` inside `ZioHandOver` with one bridge), giving both `preflightCall` and
 * `preflightCallMap` leak-free cancel-vs-completion hand-over on every interpreter.
 */
private[wsclient] trait FuturePreflight extends NativePreflight {
  def startPreflight[A](stream: AsyncStream[A]): NeutralRunner.PreflightRun[A]

  override def preflightCall[A](stream: AsyncStream[A]): AsyncCall[AsyncStream[A]] =
    preflightCallMap[A, AsyncStream[A]](stream, identity, PartialFunction.empty)

  override def preflightCallMap[A, B](
    stream: AsyncStream[A],
    f: AsyncStream[A] => B,
    recovery: PartialFunction[Throwable, AsyncCall[B]]
  ): AsyncCall[B] =
    RunPreflight(stream, f, recovery)
}

/**
 * A [[CallRun]] whose result holds a releasable resource (e.g. a preflighted stream): if
 * `result` completes after the enclosing call already lost a cancel race and will drop the
 * value, the interpreter calls `discard(value)` to release it.
 */
private[wsclient] trait DiscardableCallRun[+A] extends CallRun[A] {
  def discard(value: Any): Unit
}

private[wsclient] object NativePreflight {

  /** What every run but the first of a preflighted stream fails with. */
  def singleRunOnly(): IllegalStateException =
    new IllegalStateException("A preflighted stream supports a single run only")
}

/**
 * Marks a [[io.cequence.wsclient.stream.NativeCall]] whose `start()` is a plain `Future` run
 * (an Akka / Pekko preflight): the `Future` interpreter - the call's own - counts no bridge
 * for it, where any other interpreter (ZIO) does, as for every foreign leaf. It is still a
 * native leaf: its `cancel()` is what a cancelled call reaches.
 */
private[wsclient] trait FutureBackedCall
