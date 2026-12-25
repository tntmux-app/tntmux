# Terminal desktop

The Gradle module `:feature:desktop` owns desktop interaction, tile chrome,
layout, and terminal placement. It uses `:core:connections`, `:core:model`,
`:core:input`, `:core:ui`, `:core:workspace`, `:programs`, `:terminal:input`,
and `:termlib`. Pane-divider and close-reason types come from the generated
`:ffi` bindings. Other feature screens enter through app-provided callbacks.
Host tests use `:core:testing`, its Compose fixtures, `:core:data`, and
`:terminal:engine`.

`DesktopView` receives Android events and schedules frames. For an interaction,
start with its owner.

| Interaction                                              | Owner                                                                                                                           |
| -------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------- |
| Scroll history, send mouse input, or tap a terminal link | `DesktopTerminalTouch`                                                                                                          |
| Select text or drag a selection handle                   | `DesktopSelection`                                                                                                              |
| Follow the cursor after typing                           | `DesktopCursorFollow`                                                                                                           |
| Resize or swap panes                                     | `DesktopPaneEditor`                                                                                                             |
| Run a shortcut or prefix chord                           | `DesktopBindings`                                                                                                               |
| Open the drawer or act on a tile                         | `DesktopMenuTouch` handles the drawer target. `DesktopMenus` runs tile actions and updates the popups.                          |
| Send keys to the focused pane                            | `DesktopKeyboard` routes the editor and clipboard. `DesktopExtraKeys` fits the rows and clears held keys when the pane changes. |

From the repository root, run `scripts/dev/test.py DesktopDrawerInteractionTest
DesktopFullscreenTest`.
