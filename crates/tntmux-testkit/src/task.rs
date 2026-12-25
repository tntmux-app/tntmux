//! Tasks that a test spawns and owns.
//!
//! A task from [`spawn`] ends with its test: dropping its [`TestTask`] aborts it. A panic inside the task, such as a
//! failed assertion, fails the test, whether the test awaits the task or drops it after the task ended.

use std::future::Future;
use std::panic::resume_unwind;
use std::pin::Pin;
use std::task::{Context, Poll, Waker};

use tokio::task::{JoinError, JoinHandle};

/// A task that [`spawn`] started. Awaiting it gives the task's output, or re-raises its panic. A cancelled task's
/// output is [`Cancelled`], which [`TestTask::cancelled`] waits for.
#[must_use = "dropping a test task aborts it"]
pub struct TestTask<T> {
    handle: JoinHandle<T>,
    done: bool,
}

/// What awaiting an aborted [`TestTask`] gives in place of its output.
#[derive(Debug, PartialEq, Eq)]
pub struct Cancelled;

/// Spawns `future` on the current runtime, as a task the test owns.
pub fn spawn<F>(future: F) -> TestTask<F::Output>
where
    F: Future + Send + 'static,
    F::Output: Send + 'static,
{
    #[expect(
        clippy::disallowed_methods,
        reason = "the test owns this task: its handle aborts it on drop and re-raises its panic"
    )]
    let handle = tokio::spawn(future);
    TestTask {
        handle,
        done: false,
    }
}

impl<T> TestTask<T> {
    /// Whether the task has ended.
    pub fn is_finished(&self) -> bool {
        self.handle.is_finished()
    }

    /// Aborts the task. Awaiting [`TestTask::cancelled`] then confirms that it ended without its output.
    pub fn abort(&self) {
        self.handle.abort();
    }

    /// Waits for the task to end, and gives its output, or its panic for the test to re-raise once it has cleaned
    /// up. Fails if the task was cancelled.
    pub async fn outcome(mut self) -> std::thread::Result<T> {
        let result = (&mut self.handle).await;
        self.done = true;
        match result {
            Ok(output) => Ok(output),
            Err(error) if error.is_panic() => Err(error.into_panic()),
            Err(error) => panic!("the test task ended without its output: {error}"),
        }
    }

    /// Waits for the task to end, and fails unless it ended by [`TestTask::abort`].
    pub async fn cancelled(mut self) -> Cancelled {
        let result = (&mut self.handle).await;
        self.done = true;
        match result {
            Err(error) if error.is_cancelled() => Cancelled,
            Err(error) => resume_unwind(error.into_panic()),
            Ok(_) => panic!("the test task finished instead of being cancelled"),
        }
    }
}

fn output<T>(result: Result<T, JoinError>) -> T {
    match result {
        Ok(output) => output,
        Err(error) if error.is_panic() => resume_unwind(error.into_panic()),
        Err(error) => panic!("the test task ended without its output: {error}"),
    }
}

impl<T> Future for TestTask<T> {
    type Output = T;

    fn poll(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<T> {
        let polled = Pin::new(&mut self.handle).poll(cx);
        if polled.is_ready() {
            self.done = true;
        }
        polled.map(output)
    }
}

impl<T> Drop for TestTask<T> {
    fn drop(&mut self) {
        self.handle.abort();
        if self.done || !self.handle.is_finished() || std::thread::panicking() {
            return;
        }
        // The task ended before the test dropped it, so its result is ready without waiting. Unconstrained, so a
        // test that spent its cooperative budget still gets the result rather than Pending.
        let mut result = tokio::task::unconstrained(&mut self.handle);
        if let Poll::Ready(Err(error)) =
            Pin::new(&mut result).poll(&mut Context::from_waker(Waker::noop()))
            && error.is_panic()
        {
            resume_unwind(error.into_panic());
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn awaiting_gives_the_output() {
        assert_eq!(7, spawn(async { 7 }).await);
    }

    #[tokio::test]
    #[should_panic(expected = "inside the task")]
    async fn awaiting_re_raises_the_tasks_panic() {
        spawn(async { panic!("inside the task") }).await;
    }

    #[tokio::test]
    #[should_panic(expected = "ended before the drop")]
    async fn dropping_a_task_that_panicked_re_raises_its_panic() {
        let task = spawn(async { panic!("ended before the drop") });
        while !task.is_finished() {
            tokio::task::yield_now().await;
        }
        drop(task);
    }

    #[tokio::test]
    #[should_panic(expected = "ended before the budget ran out")]
    async fn dropping_a_task_that_panicked_re_raises_its_panic_after_the_test_spent_its_budget() {
        let task = spawn(async { panic!("ended before the budget ran out") });
        while !task.is_finished() {
            tokio::task::yield_now().await;
        }
        // Each ready receive spends a unit of the test task's cooperative budget, 128 a turn.
        let (tx, mut rx) = tokio::sync::mpsc::channel(256);
        for message in 0..256 {
            tx.try_send(message).unwrap();
        }
        for _ in 0..256 {
            rx.recv().await.unwrap();
        }
        drop(task);
    }

    #[tokio::test]
    async fn dropping_a_running_task_aborts_it() {
        let (tx, rx) = tokio::sync::oneshot::channel::<()>();
        let task = spawn(async move {
            let _tx = tx;
            std::future::pending::<()>().await;
        });
        drop(task);
        assert!(rx.await.is_err(), "the aborted task dropped its sender");
    }

    #[tokio::test]
    async fn outcome_holds_the_panic_for_the_test_to_re_raise() {
        assert_eq!(7, spawn(async { 7 }).outcome().await.unwrap());
        let panic = spawn(async { panic!("held") }).outcome().await.unwrap_err();
        assert_eq!(Some(&"held"), panic.downcast_ref::<&str>());
    }

    #[tokio::test]
    async fn an_aborted_task_is_cancelled() {
        let task = spawn(std::future::pending::<()>());
        task.abort();
        assert_eq!(Cancelled, task.cancelled().await);
    }

    #[tokio::test]
    #[should_panic(expected = "finished instead of being cancelled")]
    async fn cancelled_fails_a_task_that_finished() {
        let task = spawn(async {});
        while !task.is_finished() {
            tokio::task::yield_now().await;
        }
        task.cancelled().await;
    }
}
