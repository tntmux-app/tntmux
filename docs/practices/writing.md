# Docs

## Style guides

| Text                                | Guide                                                                                                                                                  |
| ----------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Docs, comments, and other prose     | [Google developer documentation style guide](https://developers.google.com/style)                                                                      |
| Kotlin                              | [Android Kotlin style guide](https://developer.android.com/kotlin/style-guide)                                                                         |
| Rust                                | [Google Rust style guide](https://google.github.io/styleguide/rustguide.html)                                                                          |
| Python                              | [Google Python style guide](https://google.github.io/styleguide/pyguide.html)                                                                          |
| Shell                               | [Google shell style guide](https://google.github.io/styleguide/shellguide.html)                                                                        |
| Java                                | [Google Java style guide](https://google.github.io/styleguide/javaguide.html)                                                                          |
| C and C++                           | [Google C++ style guide](https://google.github.io/styleguide/cppguide.html)                                                                            |
| Markdown                            | [Google Markdown style guide](https://google.github.io/styleguide/docguide/style.html)                                                                 |
| Commit messages and PR descriptions | [Google's guide to change descriptions](https://google.github.io/eng-practices/review/developer/cl-descriptions.html), with an optional `area:` prefix |
| UI text                             | [Material's communication principles](https://codelabs.developers.google.com/codelabs/material-communication-guidance)                                 |
| Patches to third-party code         | the upstream project's style                                                                                                                           |

## Where docs go

| Content                             | Home                                     |
| ----------------------------------- | ---------------------------------------- |
| Code map and invariants, by layer   | [ARCHITECTURE.md](../../ARCHITECTURE.md) |
| Behavior, by feature                | [docs/behavior/](../behavior/README.md)  |
| Design decisions                    | [docs/adr/](../adr/README.md)            |
| How a subsystem works               | a topic doc in `docs/`                   |
| Building, testing, and contributing | [CONTRIBUTING.md](../../CONTRIBUTING.md) |
| Using the app                       | [user guide](../user-guide.md)           |
| Work, bugs, and limitations         | GitHub issues                            |
| Test evidence                       | the PR                                   |
| History                             | Git                                      |

## Keep docs concise

Keep rule and policy sections brief: state the goal, what is protected, the
tools, and the exception path. Leave out step-by-step procedures, historical
rationale, and per-item analysis unless the doc's purpose requires them.
