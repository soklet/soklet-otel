from contextlib import redirect_stderr, redirect_stdout
import importlib.util
import io
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch


SPEC = importlib.util.spec_from_file_location("evolution_switches", Path(__file__).with_name("verify-evolution-switches.py"))
CHECK = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(CHECK)


class EvolutionSwitchTests(unittest.TestCase):
    def test_comments_and_literals_cannot_supply_the_default(self):
        for fake in ('/* default -> true; */', '// default -> true;\n',
                     'case A -> "default";', 'case A -> """\ndefault -> true;\n""";'):
            count, missing = CHECK.switches_without_default('switch (value) { ' + fake + ' case B -> false; }')
            self.assertEqual((1, [1]), (count, missing))

    def test_nested_default_does_not_protect_outer_switch(self):
        self.assertEqual((2, [1]), CHECK.switches_without_default(
            'switch (outer) { case A -> switch (inner) { default -> true; }; }'))

    def test_top_level_defaults_cover_statement_and_expression_switches(self):
        self.assertEqual((2, []), CHECK.switches_without_default(
            'switch ((outer)) { default: break; }\nreturn switch (value()) { case A -> true; default -> false; };'))

    def test_outer_default_does_not_protect_nested_switch(self):
        self.assertEqual((2, [3]), CHECK.switches_without_default(
            'switch (outer) {\n default -> {\n switch (inner) { case A -> true; }\n }\n}'))

    def test_unclosed_switch_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "Unclosed switch body"):
            CHECK.switches_without_default('switch (value) { default -> true;')


class ProjectSwitchTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.project = Path(self.temporary.name)
        self.sources = self.project / "src/main/java"
        self.sources.mkdir(parents=True)

    def write_source(self, relative, source):
        path = self.sources / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(source)
        return path

    def test_verifies_new_types_without_core_checkout_or_inventories(self):
        self.write_source('example/FutureType.java',
                          'import com.soklet.FutureEnum;\n'
                          'class FutureType { Object value(FutureEnum value) {\n'
                          'return switch (value) { default -> null; }; } }')
        self.assertEqual(1, CHECK.verify(self.project))
        self.assertFalse((self.project / 'api').exists())

    def test_no_switches_or_known_enum_imports_are_required(self):
        self.write_source('example/NoSwitch.java', 'class NoSwitch {}')
        self.assertEqual(0, CHECK.verify(self.project))

    def test_missing_default_in_any_production_file_is_rejected(self):
        self.write_source('example/Good.java',
                          'class Good { int value(int value) { return switch (value) { default -> 1; }; } }')
        bad = self.write_source('example/nested/Bad.java',
                                'class Bad {\n int value(int value) {\n'
                                'return switch (value) { case 1 -> 1; }; } }')
        with self.assertRaises(ValueError) as failure:
            CHECK.verify(self.project)
        self.assertIn(f'{bad}:3: production switch needs a forward-compatible default', str(failure.exception))

    def test_only_production_sources_are_checked(self):
        self.write_source('example/Good.java', 'switch (value) { default -> true; }')
        tests = self.project / 'src/test/java'
        tests.mkdir(parents=True)
        (tests / 'Fixture.java').write_text('switch (value) { case A -> true; }')
        self.assertEqual(1, CHECK.verify(self.project))

    def test_missing_production_source_directory_is_rejected(self):
        with self.assertRaisesRegex(ValueError, 'Missing production source directory'):
            CHECK.verify(self.project / 'missing')

    def test_cli_only_requires_project_directory(self):
        self.write_source('example/Good.java', 'switch (value) { default -> true; }')
        output = io.StringIO()
        with patch.object(sys, 'argv', ['verify-evolution-switches.py', '--project-directory', str(self.project)]), redirect_stdout(output):
            self.assertEqual(0, CHECK.main())
        self.assertIn('Verified 1 production switches with forward-compatible defaults.', output.getvalue())

    def test_cli_reports_missing_default_and_fails(self):
        self.write_source('example/Bad.java', 'switch (value) { case A -> true; }')
        output = io.StringIO()
        with patch.object(sys, 'argv', ['verify-evolution-switches.py', '--project-directory', str(self.project)]), redirect_stderr(output):
            self.assertEqual(1, CHECK.main())
        self.assertIn('production switch needs a forward-compatible default', output.getvalue())


if __name__ == "__main__":
    unittest.main()
