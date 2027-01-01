import importlib.util
import json
import tempfile
import unittest
import zipfile
from pathlib import Path

MODULE = Path(__file__).with_name("etap.py")
SPEC = importlib.util.spec_from_file_location("etap_devkit", MODULE)
etap = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(etap)


class EtapDevkitTest(unittest.TestCase):
    def test_init_validate_pack_round_trip(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source = root / "plugin"
            etap.init_plugin(source, "org.example.test", "Test Plugin")
            files = etap.package_files(source)
            _, errors = etap.validate(files)
            self.assertEqual([], errors)
            output = root / "plugin.etap"
            with zipfile.ZipFile(output, "w", zipfile.ZIP_DEFLATED) as archive:
                for name, content in sorted(files.items()):
                    archive.writestr(name, content)
            with zipfile.ZipFile(output) as archive:
                self.assertEqual({"manifest.json", "tools/hello.js"}, set(archive.namelist()))
                self.assertIsNone(archive.testzip())

    def test_rejects_host_only_capability(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source = root / "plugin"
            etap.init_plugin(source, "org.example.test", "Test Plugin")
            manifest_path = source / "manifest.json"
            manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
            manifest["manifest"]["capabilities"] = ["not_a_real_capability"]
            manifest_path.write_text(json.dumps(manifest), encoding="utf-8")
            _, errors = etap.validate(etap.package_files(source))
            self.assertTrue(any("不支持的外部 capability" in error for error in errors))

    def test_rejects_unreferenced_script(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source = root / "plugin"
            etap.init_plugin(source, "org.example.test", "Test Plugin")
            (source / "tools/extra.js").write_text("(function(){return true})()", encoding="utf-8")
            _, errors = etap.validate(etap.package_files(source))
            self.assertTrue(any("未被任何 payload 引用" in error for error in errors))

    def test_rejects_duplicate_capabilities(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source = root / "plugin"
            etap.init_plugin(source, "org.example.test", "Test Plugin")
            manifest_path = source / "manifest.json"
            manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
            manifest["manifest"]["capabilities"] = ["agent_tools", "agent_tools"]
            manifest_path.write_text(json.dumps(manifest), encoding="utf-8")
            _, errors = etap.validate(etap.package_files(source))
            self.assertTrue(any("不得重复" in error for error in errors))


if __name__ == "__main__":
    unittest.main()
