package edu.tufts.eaftan.hprofparser.parser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import edu.tufts.eaftan.hprofparser.handler.NullRecordHandler;
import edu.tufts.eaftan.hprofparser.parser.datastructures.Value;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPOutputStream;
import org.junit.Test;

/** Dumps the parser cannot fully read: it keeps what precedes the problem and reports what it lost. */
public class RobustParseTest {

  private static final int ID = 8;

  /** Records the primitive arrays the parser delivers (once per pass). */
  private static class Collect extends NullRecordHandler {
    final List<Long> arrays = new ArrayList<>();
    final List<String> strings = new ArrayList<>();

    @Override
    public void primArrayDump(long objId, int stackTraceSerialNum, byte elemType, Value<?>[] elems) {
      arrays.add(objId);
    }

    @Override
    public void stringInUTF8(long id, String data) {
      strings.add(data);
    }
  }

  private static byte[] header() throws IOException {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    DataOutputStream o = new DataOutputStream(b);
    o.writeBytes("JAVA PROFILE 1.0.2");
    o.writeByte(0);
    o.writeInt(ID);
    o.writeLong(0);
    return b.toByteArray();
  }

  private static byte[] record(int tag, byte[] body) throws IOException {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    DataOutputStream o = new DataOutputStream(b);
    o.writeByte(tag);
    o.writeInt(0);
    o.writeInt(body.length);
    o.write(body);
    return b.toByteArray();
  }

  private static byte[] utf8(long id, String s) throws IOException {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    DataOutputStream o = new DataOutputStream(b);
    o.writeLong(id);
    o.writeBytes(s);
    return record(0x01, b.toByteArray());
  }

  /** A primitive array sub-record: an int[] with one element. */
  private static byte[] intArray(long id) throws IOException {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    DataOutputStream o = new DataOutputStream(b);
    o.writeByte(0x23);
    o.writeLong(id);
    o.writeInt(0);
    o.writeInt(1);
    o.writeByte(10);    // int
    o.writeInt(42);
    return b.toByteArray();
  }

  private static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      b.write(p, 0, p.length);
    }
    return b.toByteArray();
  }

  private static Collect parse(byte[] dump, boolean gzip, List<String> problems, boolean[] complete)
      throws IOException {
    File f = File.createTempFile("robust", ".hprof");
    f.deleteOnExit();
    try (FileOutputStream out = new FileOutputStream(f)) {
      if (gzip) {
        try (GZIPOutputStream g = new GZIPOutputStream(out)) {
          g.write(dump);
        }
      } else {
        out.write(dump);
      }
    }
    Collect c = new Collect();
    HprofParser p = new HprofParser(c);
    p.parse(f);
    problems.addAll(p.getProblems());
    complete[0] = p.isComplete();
    return c;
  }

  private static byte[] validDump() throws IOException {
    return concat(header(), utf8(1, "a"), record(0x1c, concat(intArray(100), intArray(101))), record(0x2c, new byte[0]));
  }

  @Test
  public void validDumpIsComplete() throws IOException {
    List<String> problems = new ArrayList<>();
    boolean[] complete = new boolean[1];
    Collect c = parse(validDump(), false, problems, complete);
    assertTrue(complete[0]);
    assertEquals(Arrays.asList(), problems);
    assertEquals(Arrays.asList(100L, 101L), c.arrays);
  }

  @Test
  public void gzipDumpIsReadByContent() throws IOException {
    List<String> problems = new ArrayList<>();
    boolean[] complete = new boolean[1];
    Collect c = parse(validDump(), true, problems, complete);
    assertTrue(complete[0]);
    assertEquals(Arrays.asList(100L, 101L), c.arrays);
  }

  @Test
  public void unknownTopLevelRecordIsSkipped() throws IOException {
    byte[] dump = concat(header(), utf8(1, "a"), record(0x77, new byte[] {1, 2, 3}),
        record(0x1c, intArray(100)), utf8(2, "b"), record(0x2c, new byte[0]));
    List<String> problems = new ArrayList<>();
    boolean[] complete = new boolean[1];
    Collect c = parse(dump, false, problems, complete);
    assertFalse(complete[0]);
    assertEquals(1, problems.size());
    assertTrue(problems.get(0), problems.get(0).contains("0x77"));
    assertEquals(Arrays.asList(100L), c.arrays);
    assertEquals(Arrays.asList("a", "b"), c.strings);
  }

  @Test
  public void unknownSubRecordLosesOnlyTheRestOfItsSegment() throws IOException {
    byte[] bad = concat(intArray(100), new byte[] {(byte) 0x7e, 9, 9, 9, 9}, intArray(101));
    byte[] dump = concat(header(), record(0x1c, bad), record(0x1c, intArray(102)), record(0x2c, new byte[0]));
    List<String> problems = new ArrayList<>();
    boolean[] complete = new boolean[1];
    Collect c = parse(dump, false, problems, complete);
    assertFalse(complete[0]);
    assertEquals(1, problems.size());
    assertTrue(problems.get(0), problems.get(0).contains("0x7e"));
    assertEquals(Arrays.asList(100L, 102L), c.arrays);
  }

  @Test
  public void androidSubRecordsAreParsed() throws IOException {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    DataOutputStream o = new DataOutputStream(b);
    o.writeByte(0xfe); o.writeInt(1); o.writeLong(7);                     // heap dump info
    for (int tag : new int[] {0x89, 0x8a, 0x8b, 0x8c, 0x8d, 0x90}) {      // id-only roots
      o.writeByte(tag); o.writeLong(tag);
    }
    o.writeByte(0x8e); o.writeLong(5); o.writeInt(1); o.writeInt(2);      // JNI monitor
    o.writeByte(0xc3); o.writeLong(6); o.writeInt(0); o.writeInt(3); o.writeByte(10);   // array without data
    final List<Integer> seen = new ArrayList<>();
    Collect c = new Collect() {
      @Override public void rootAndroid(int tag, long objId) { seen.add(tag); }
      @Override public void rootJNIMonitor(long objId, int t, int d) { seen.add(0x8e); }
      @Override public void primArrayNoDataDump(long objId, int s, int n, byte e) { seen.add(0xc3); }
      @Override public void heapDumpInfo(int heapType, long name) { seen.add(0xfe); }
    };
    byte[] dump = concat(header(), record(0x1c, concat(b.toByteArray(), intArray(100))), record(0x2c, new byte[0]));
    File f = File.createTempFile("android", ".hprof");
    f.deleteOnExit();
    try (FileOutputStream out = new FileOutputStream(f)) {
      out.write(dump);
    }
    HprofParser p = new HprofParser(c);
    p.parse(f);
    assertTrue(p.getProblems().toString(), p.isComplete());
    assertEquals(Arrays.asList(0xfe, 0x89, 0x8a, 0x8b, 0x8c, 0x8d, 0x90, 0x8e, 0xc3), seen);
    assertEquals(Arrays.asList(100L), c.arrays);
  }

  @Test
  public void truncatedDumpKeepsWhatPrecedesTheCut() throws IOException {
    byte[] full = concat(header(), utf8(1, "a"), record(0x1c, concat(intArray(100), intArray(101))));
    byte[] cut = Arrays.copyOf(full, full.length - 3);    // inside the second array
    List<String> problems = new ArrayList<>();
    boolean[] complete = new boolean[1];
    Collect c = parse(cut, false, problems, complete);
    assertFalse(complete[0]);
    assertEquals(1, problems.size());
    assertTrue(problems.get(0), problems.get(0).contains("truncated"));
    assertEquals(Arrays.asList(100L), c.arrays);
  }
}
