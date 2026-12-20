import sqlite3
import unittest
from catalog import create_catalog,report,norm

sources={"test":{"scope":"synthetic","receipt":"synthetic:master-test"}}
def line(cue,locale,text,**changes):
 r=dict(game="synthetic",build="test-A",mission="M1",scene="s",cue_id=cue,pack_id="M1",chapter="1",
   speaker="Mira",ordinal=1,kind="main",ps5_verified=False,locale=locale,text=text,source_id="test")
 r.update(changes)
 return r

class CatalogTest(unittest.TestCase):
 def test_pairs_missing_versions_conflicts_and_repeats(self):
  en=line("a","en-US","We wait by the river.")
  tr=line("a","tr-TR","Nehir kenarında bekleriz.")
  with sqlite3.connect(":memory:") as c:
   create_catalog(c,sources,[en,tr,en,line("b","en-US",en["text"],ordinal=2),
    line("c","tr-TR","Tek metin"),line("a","tr-TR","Başka sürüm",build="test-B"),
    line("d","en-US","Go now"),line("d","en-US","Come back")],True)
   self.assertEqual(report(c)["counts"],[("conflict","main",1),("missing_en","main",2),("missing_tr","main",1),("paired","main",1)])
   self.assertEqual(report(c)["duplicate_rows"],1)
   self.assertEqual(report(c)["colliding_exact_keys_within_mission"],1)
   self.assertEqual(c.execute("PRAGMA integrity_check").fetchone()[0],"ok")
 def test_receipt_cannot_be_silently_inferred(self):
  with sqlite3.connect(":memory:") as c:
   with self.assertRaises(ValueError):
    create_catalog(c,{"test":{"scope":"unverified","receipt":"README"}},[line("c","tr-TR","Örnek.")])
 def test_same_raw_key_different_scene_does_not_join(self):
  with sqlite3.connect(":memory:") as c:
   create_catalog(c,sources,[line("c","en-US","Wait here."),line("c","tr-TR","Bekle.",scene="other")],True)
   self.assertEqual(report(c)["counts"],[("missing_en","main",1),("missing_tr","main",1)])
 def test_normalization_does_not_merge_source_identity(self):
  self.assertEqual(norm("Don’t GO…"),"dont go")
if __name__=="__main__": unittest.main()
