import importlib.util
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

spec=importlib.util.spec_from_file_location('fourway',Path(__file__).with_name('run-fourway.py'))
module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)

class FourWay(unittest.TestCase):
    def test_frozen_inputs_and_native_config_without_embedding_credentials(self):
        with TemporaryDirectory() as folder:
            p=Path(folder)
            for name in ('answer.json','evaluation-database.json','judge.json'):(p/name).write_text('{}',encoding='utf-8')
            command=module.command(p,p/'out',live=True,resume=True)
            self.assertIn('--database-config',command)
            self.assertIn('--judge-config',command)
            self.assertIn('--resume',command)
            self.assertNotIn('--embedding-config',command)
            self.assertIn('8192',command)
            self.assertEqual(command[command.index('--modes')+1:command.index('--embedding-cache')],['keyword','vector','hybrid','hybrid-expansion'])
            self.assertNotIn('holdout-candidate',command)
            offline=module.command(p,p/'out')
            self.assertNotIn('--live',offline)
            self.assertNotIn('--config',offline)
            self.assertNotIn('--judge-config',offline)

    def test_missing_configuration_fails_locally(self):
        with TemporaryDirectory() as folder:
            with self.assertRaises(ValueError):module.command(folder,Path(folder)/'out',True)

if __name__=='__main__':unittest.main()
