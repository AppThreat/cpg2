package io.shiftleft.passes

import scala.annotation.nowarn
import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.util.{Failure, Success, Try}

/** Runs tasks on an execution context so that every Throwable, fatal ones included, reaches the
  * thread that waits for the result.
  *
  * `scala.concurrent.Future.apply` rethrows a fatal Throwable (a `LinkageError` such as
  * `NoSuchFieldError`, a `StackOverflowError`, an `OutOfMemoryError`) on the worker without
  * completing the future, so an `Await.result` with no timeout waits forever. A failed `Promise`
  * would complete, but it boxes such errors in an `ExecutionException`. Here the outcome travels as
  * a `Try` inside a successful future, so `await` rethrows the original Throwable.
  */
private[passes] object FatalSafeTasks:

    @nowarn("id=E235") // Throwable on purpose: fatal errors must reach the caller
    def submit[A](body: => A)(using ec: ExecutionContext): Future[Try[A]] =
        val promise = Promise[Try[A]]()
        def outcome: Try[A] =
            try Success(body)
            catch case t: Throwable => Failure(t)
        try ec.execute(() => promise.success(outcome))
        catch case t: Throwable => promise.success(Failure(t))
        promise.future

    def await[A](future: Future[Try[A]]): A = Await.result(future, Duration.Inf).get
end FatalSafeTasks
