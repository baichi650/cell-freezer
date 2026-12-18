import importlib.util
import pathlib
import sys
import unittest
from unittest import mock

SOURCE = pathlib.Path(__file__).resolve().parents[1] / "deploy-package/docker/freezer_app.py"
SPEC = importlib.util.spec_from_file_location("freezer_docker_fs_backend", SOURCE)
BACKEND = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = BACKEND
SPEC.loader.exec_module(BACKEND)


class MountedFsStorageTests(unittest.TestCase):
    def test_resolve_path_stays_within_root(self) -> None:
        root = pathlib.Path('<repo>/test-root')
        store = BACKEND.MountedFsStorage(root)
        resolved = store.resolve_path('attachments/box1/A1/file.bin')
        self.assertEqual(resolved, (root / 'attachments/box1/A1/file.bin').resolve())

    def test_write_json_uses_atomic_writer(self) -> None:
        root = pathlib.Path('<repo>/test-root')
        store = BACKEND.MountedFsStorage(root)
        with mock.patch.object(BACKEND, 'atomic_write_json') as writer:
            result = store.write_json('manifest.json', {'ok': True})
        self.assertTrue(result.get('ok'))
        writer.assert_called_once()

    def test_delete_missing_is_not_fatal(self) -> None:
        root = pathlib.Path('<repo>/test-root')
        store = BACKEND.MountedFsStorage(root)
        with mock.patch.object(pathlib.Path, 'exists', return_value=False):
            result = store.delete('attachments/missing.bin')
        self.assertTrue(result.get('ok'))
        self.assertEqual(int(result.get('status') or 0), 404)


class BoxCommitLockTests(unittest.TestCase):
    def test_lock_dir_is_created(self) -> None:
        root = pathlib.Path('<repo>/test-locks')
        with mock.patch.object(pathlib.Path, 'mkdir') as mkdir_mock:
            BACKEND.BoxCommitLock(root)
        mkdir_mock.assert_called()


if __name__ == '__main__':
    unittest.main()
