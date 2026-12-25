#!/usr/bin/env python3
"""Find literal user-visible text in first-party Android presentation calls."""

import re
import sys
from pathlib import Path

from package_cycles import code


# Display parameters in declaration order. None marks a non-display parameter.
TEXT_ARGUMENTS = {
    "Text": ("text",),
    "BasicText": ("text",),
    "Icon": (None, "contentDescription"),
    "Image": (None, "contentDescription"),
    "setText": ("text",),
    "setHint": ("hint",),
    "setContentDescription": ("contentDescription",),
    "setContentTitle": ("title",),
    "setContentText": ("text",),
    "setTicker": ("tickerText",),
    "NotificationChannel": (None, "name"),
    "makeText": (None, "text"),
    "newPlainText": ("label",),
    "announceForAccessibility": ("text",),
    "described": ("text",),
    "RouteScaffold": ("title", "subtitle", None, "backContentDescription"),
    "PanelSection": ("title",),
    "SectionTitle": ("title",),
    "SettingSwitch": ("title", "summary"),
    "SettingStepper": ("title", "value"),
    "DrawerAction": ("label", None, None, "detail", "description"),
    "AboutSection": ("title", "text", "action"),
    "CustomAccessibilityAction": ("label",),
    "Notification.Action.Builder": (None, "title"),
    "UiMessage.Literal": ("value",),
    "RouteFailure": ("title", "message"),
    "ErrorState": ("message",),
    "SessionErrorState": ("message",),
    "SaveError": ("text",),
    "HostField": (None, None, "label", "error", None, None, "supportingText"),
    "AuthChoice": (None, "label"),
    "SelectionButton": ("label", "description"),
    "KeyCap": ("label", "description"),
    "Step": (None, "label"),
    "BarColorPicker": (None, None, "error", "title"),
    "NameForm": ("open", "label", "confirm"),
    "Swatch": ("name",),
    "showSnackbar": ("message", "actionLabel"),
}
TEXT_NAMES = {
    "text",
    "hint",
    "contentDescription",
    "title",
    "label",
    "summary",
    "description",
    "detail",
    "action",
    "value",
    "supportingText",
    "actionLabel",
    "onClickLabel",
    "onLongClickLabel",
    "stateDescription",
    "paneTitle",
    "subtitle",
    "backContentDescription",
}
ANIMATION_CALLS = {
    "AnimatedContent",
    "AnimatedVisibility",
    "Crossfade",
    "rememberInfiniteTransition",
    "rememberTransition",
    "updateTransition",
}
PROPERTY = re.compile(
    r"(?:\b(?:contentDescription|stateDescription|paneTitle|onClickLabel|onLongClickLabel)|\.\s*(?:text|hint))\s*=\s*$"
)
TOKEN = re.compile(r"\w+|[^\s]")
MARK = "\x01"


def violations(source):
    """Return the line numbers of literals passed directly to UI sinks."""
    spans = []
    masked = list(code(source, spans))
    # A template, including nested calls in its expressions, is one argument.
    for start, end in sorted(spans, reverse=True):
        for i in range(start, end):
            if masked[i] != "\n":
                masked[i] = " "
        if source[start:end] not in ('""', '""""""'):
            masked[start] = MARK
    text = "".join(masked)
    stack = []
    previous = ""
    for match in TOKEN.finditer(text):
        token = match.group()
        if token == MARK:
            target = None
            if stack:
                call, position, offset = stack[-1]
                if call:
                    parameters = TEXT_ARGUMENTS.get(call, ())
                    named = re.match(
                        r"\s*(\w+)\s*=(?!=)", text[offset : match.start()]
                    )
                    if named:
                        name = named[1]
                        # Compose animation labels identify traces in the animation inspector.
                        inspector_label = name == "label" and (
                            call in ANIMATION_CALLS
                            or call.startswith("animate")
                        )
                        target = (
                            not inspector_label
                            and name in TEXT_ARGUMENTS.get(call, TEXT_NAMES)
                        )
                    else:
                        target = (
                            position < len(parameters)
                            and parameters[position] is not None
                        )
            if target or PROPERTY.search(
                text[max(0, match.start() - 100) : match.start()]
            ):
                yield source.count("\n", 0, match.start()) + 1
        elif token in ("(", "{", "["):
            call = previous if token == "(" else None
            if call in ("Builder", "Literal"):
                qualifier = re.search(
                    r"\b(Notification\s*\.\s*Action\s*\.\s*Builder|UiMessage\s*\.\s*Literal)\s*$",
                    text[max(0, match.start() - 100) : match.start()],
                )
                if qualifier:
                    call = re.sub(r"\s+", "", qualifier[1])
            stack.append((call, 0, match.end()))
        elif token in (")", "}", "]"):
            if stack:
                stack.pop()
        elif token == "," and stack:
            call, position, _ = stack[-1]
            stack[-1] = (call, position + 1, match.end())
        previous = token


def main(root):
    errors = []
    for path in sorted(root.glob("android/**/src/main/kotlin/**/*.kt")):
        rel = path.relative_to(root)
        if rel.parts[1:3] == ("core", "testing"):
            continue
        for line in sorted(set(violations(path.read_text()))):
            errors.append(
                f"{rel}:{line}: move user-visible text to an Android string or plural resource"
            )
    if errors:
        print("\n".join(errors), file=sys.stderr)
    return bool(errors)


if __name__ == "__main__":
    sys.exit(main(Path(__file__).resolve().parents[2]))
