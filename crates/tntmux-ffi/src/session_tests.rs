use crate::session::{MAX_INPUT_BYTES, validate_input_len};
use crate::{InvalidArgumentReason, RetryClass, TntmuxError};

#[test]
fn ffi_input_limit_is_exact_and_typed() {
    assert!(validate_input_len(MAX_INPUT_BYTES).is_ok());
    assert!(matches!(
        validate_input_len(MAX_INPUT_BYTES + 1),
        Err(TntmuxError::InvalidArgument {
            reason: InvalidArgumentReason::InputTooLarge,
            retry: RetryClass::Fatal
        })
    ));
}
