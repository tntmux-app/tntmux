import io
import tempfile
import unittest
from contextlib import redirect_stderr
from pathlib import Path

from ui_strings import main, violations


class UiStringsTest(unittest.TestCase):
    def test_names_user_visible_literals(self):
        source = '''Text("Add tile")
            Text(text = "Window ${window.name}")
            Icon(Icons.Add, "More")
            view.text = "Ready"
            semantics { contentDescription = "Action" }
            builder.setContentTitle("Connected")
            Modifier.described("Rows")
            DrawerAction(action, icon, true, description = "Choose")
            SettingSwitch(title, """A long description""", true, enabled)
            NotificationChannel(CHANNEL_ID, "Workspace", priority)
            CustomAccessibilityAction("Move left") { move(-1) }
            Notification.Action.Builder(null, "Disconnect all", intent)
            AboutSection(title, url, "Open in browser", action)
            Modifier.clickable(onClickLabel = "Show", onClick = show)
            UiMessage.Literal(value = "Host could not be saved")
            SettingStepper(title, "Unavailable", onDecrease, onIncrease)'''
        self.assertEqual(list(range(1, 17)), list(violations(source)))

    def test_accepts_resources_and_program_data(self):
        source = """// Text("documentation")
            Text(stringResource(R.string.label, data["name"]))
            Text(userLabel, modifier = Modifier.testTag("title"))
            val message = "Text(fake)"
            Icon(Icons.Add, contentDescription = null)
            UiMessage.Literal(error.message)
            view.text = ""
            ClipData.newPlainText(label, "cat")"""
        self.assertEqual([], list(violations(source)))

    def test_checks_desktop_sources_and_leaves_test_expectations_and_upstream_alone(
        self,
    ):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            desktop = Path("android/feature/desktop/src/main/kotlin/Menu.kt")
            for path in (
                desktop,
                Path("android/app/src/test/kotlin/MenuTest.kt"),
                Path("android/core/testing/src/main/kotlin/Fakes.kt"),
                Path("third_party/termlib/lib/src/main/kotlin/Upstream.kt"),
            ):
                (root / path).parent.mkdir(parents=True)
                (root / path).write_text('Text("Settings")')
            error = io.StringIO()
            with redirect_stderr(error):
                self.assertTrue(main(root))
                self.assertEqual(
                    [str(desktop)],
                    [
                        line.split(":1:")[0]
                        for line in error.getvalue().splitlines()
                    ],
                )
                (root / desktop).write_text(
                    "Text(stringResource(R.string.settings))"
                )
                self.assertFalse(main(root))

    def test_checks_custom_presenters_and_snackbars(self):
        calls = [
            'RouteFailure(title = "Host unavailable", message = reason, onRetry = retry)',
            'RouteFailure(title, "Try again", retry, back)',
            'HostField(address, update, label = "Address", error = "Enter an address")',
            'HostField(address, update, label, "Enter an address")',
            'AuthChoice(selected, "Password", choose)',
            'SelectionButton("Copy", "Copy the selection", copy)',
            'ErrorState("Hosts could not be loaded", retry)',
            'SessionErrorState("Cannot load sessions", retry)',
            'SaveError("Cannot save")',
            'SettingStepper(title, value = "Disabled", enabled = true)',
            'KeyCap(label, "Control modifier", modifier, false)',
            'Step(icon, "Next page", next, enabled, navigate)',
            'BarColorPicker(color, change, error, "Title bar")',
            'NameForm(open, label, "Create", enabled, problem, create)',
            'Swatch("Teal", hex, selected, onClick = choose)',
            'snackbar.showSnackbar("Host saved", actionLabel = "Undo")',
            'NewPresenter(model, title = "Settings")',
        ]
        for call in calls:
            with self.subTest(call=call):
                self.assertEqual(
                    [1] * (call.count('"') // 2), list(violations(call))
                )

    def test_animation_inspector_labels_can_be_literals(self):
        source = """Crossfade(expanded, label = "drawer fade") { Text("Connected") }
            updateTransition(expanded, label = "expand")
            AnimatedContent(state, label = "screen") { content(it) }
            AnimatedVisibility(visible, label = "toolbar") { toolbar() }
            rememberInfiniteTransition(label = "pulse")
            rememberTransition(transitionState, label = "details")
            transition.animateFloat(label = "opacity") { opacity(it) }
            animateDpAsState(target, label = "drawer")
            KeyCap(label = "Control", description = description, modifier = modifier, monospace = true)"""
        self.assertEqual([1, 9], list(violations(source)))

    def test_preserves_identifiers_and_resource_format_arguments(self):
        source = """BarColorPicker(value = "#1E9E8A", onValue = change, error = null)
            HostField(value = "host.example", onValueChange = update, label = label, error = problem)
            Swatch(name = stringResource(R.string.teal), hex = "#1E9E8A", selected = true)
            HostField(address, update, label = stringResource(R.string.address), error = problem)
            snackbar.showSnackbar(stringResource(R.string.saved, host.name))
            NewPresenter(title = stringResource(R.string.name, data["name"]))
            Modifier.testTag("host")"""
        self.assertEqual([], list(violations(source)))
