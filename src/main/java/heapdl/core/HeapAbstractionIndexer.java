package heapdl.core;


import heapdl.hprof.*;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import static heapdl.core.DumpParsingUtil.fullyQualifiedMethodSignatureFromFrame;

/**
 * Created by neville on 15/03/2017.
 */
class HeapAbstractionIndexer {
    private static final String UNKNOWN = "Unknown";
    private final Map<Long, DynamicHeapObject> heapIndex = new ConcurrentHashMap<>();
    private final Map<AllocationKey, DynamicHeapObject> frameIndex = new ConcurrentHashMap<>();
    private final Snapshot snapshot;

    private final Set<DynamicFact> dynamicFacts = ConcurrentHashMap.newKeySet();

    /** Byte order of UTF-16 String values in this dump; null when the dump does not say. */
    private final Boolean utf16BigEndian;
    /** UTF-16 strings left undecoded because the dump does not record the byte order. */
    final java.util.concurrent.atomic.AtomicLong utf16Undecoded = new java.util.concurrent.atomic.AtomicLong();

    HeapAbstractionIndexer(Snapshot snapshot) {
        this.snapshot = snapshot;
        this.utf16BigEndian = utf16ByteOrder(snapshot);
    }

    /**
     * The dumping JVM's byte order for UTF-16 String values, read from the dump, first source present wins:
     * java.lang.StringUTF16.HI_BYTE_SHIFT (8 big-endian, 0 little-endian: the field String's UTF-16 code itself uses;
     * loaded only once a UTF-16 string is built at run time), jdk.internal.misc.UnsafeConstants.BIG_ENDIAN (JDK 13+, set
     * by the VM), jdk.internal.misc.Unsafe.BIG_ENDIAN (JDK 9-12), java.nio.ByteOrder.NATIVE_ORDER == BIG_ENDIAN.
     */
    static Boolean utf16ByteOrder(Snapshot snapshot) {
        Boolean[] found = new Boolean[4];
        for (JavaThing t : snapshot.getThings()) {
            if (!(t instanceof JavaClass)) {
                continue;
            }
            Map<String, String> st = new java.util.HashMap<>();
            for (JavaField f : ((JavaClass) t).getStatics()) {
                st.put(f.getName(), f.getValue());
            }
            switch (t.getClassName()) {
                case "java.lang.StringUTF16":
                    if (st.containsKey("HI_BYTE_SHIFT")) found[0] = "8".equals(st.get("HI_BYTE_SHIFT"));
                    break;
                case "jdk.internal.misc.UnsafeConstants":
                    if (st.containsKey("BIG_ENDIAN")) found[1] = "true".equals(st.get("BIG_ENDIAN"));
                    break;
                case "jdk.internal.misc.Unsafe":
                    if (st.containsKey("BIG_ENDIAN")) found[2] = "true".equals(st.get("BIG_ENDIAN"));
                    break;
                case "java.nio.ByteOrder":
                    String nat = st.get("NATIVE_ORDER"), big = st.get("BIG_ENDIAN"), little = st.get("LITTLE_ENDIAN");
                    if (nat != null && big != null && little != null && !big.equals(little)
                            && (nat.equals(big) || nat.equals(little))) {
                        found[3] = nat.equals(big);
                    }
                    break;
                default:
            }
        }
        for (Boolean b : found) {
            if (b != null) {
                return b;
            }
        }
        return null;
    }

    protected StackFrame getAllocationFrame(JavaThing obj) {
        StackTrace trace = obj.getStackTrace();
        // Store dynamic edges (from HPROF data, not separate stack traces).
        dynamicFacts.addAll(DynamicCallGraphEdge.fromStackTrace(trace));
        dynamicFacts.addAll(DynamicReachableMethod.fromStackTrace(trace));

        //JavaClass clazz = obj.getClazz();
        String clazz = obj.getClassName();
        if (trace != null && trace.getFrames().length > 0) {
            StackFrame[] frames = trace.getFrames();

            int relevantIndex = 0;
            // find index where object is allocated
            if (clazz.startsWith("[L") || clazz.equals("java.lang.Object") || !frames[0].getMethodName().equals("<init>")) {
                relevantIndex = 0;
            } else {
                for (int i = 0; i < frames.length - 1; i++) {
                    if (frames[i].getClassName().equals(clazz) && frames[i].getMethodName().equals("<init>"))
                        relevantIndex = i + 1;
                    else if (relevantIndex > 0) break;
                }
            }

            return frames[relevantIndex];
        }
        return null;

    }

    DynamicHeapObject getHeapRepresentation(JavaThing obj, Context hctx) {
        // always get the frame, even if unused, due to side-effects of 'getAllocationFrame'
        StackFrame frame = getAllocationFrame(obj);

        if (MemoryAnalyser.EXTRACT_STRING_CONSTANTS && obj.getClassName().equals("java.lang.String")) { //&& obj.toString().length() < 50) {
            String strValue = UNKNOWN;

            JavaField field = ((JavaObject) obj).getField("value");
            if (field != null) {
                JavaValueArray strObj = (JavaValueArray) snapshot.getObj(Long.parseLong(field.getValue()));
                if (strObj != null) {
                    JavaField coder = ((JavaObject) obj).getField("coder");
                    String s = decodeString(strObj, coder == null ? null : coder.getValue(), utf16BigEndian);
                    if (s == null && "1".equals(coder == null ? null : coder.getValue()) && strObj.getElements() != null) {
                        utf16Undecoded.incrementAndGet();
                    }
                    if (s != null && !s.isEmpty() && s.length() < 50) {
                        strValue = s;
                    }
                }
            }
            return new DynamicStringHeapObject(strValue);
        }

        Function<AllocationKey, DynamicHeapObject> heapObjectFromFrame = k -> {
            StackFrame f = k.getFrame();

            String fullyQualifiedMethodName = fullyQualifiedMethodSignatureFromFrame(f);

            return new DynamicNormalHeapObject(DumpParsingUtil.parseLineNumber(f.getLineNumber()), fullyQualifiedMethodName, obj.getClassName(), hctx.getRepresentation());
        };

        final AllocationKey allocationKey = new AllocationKey(frame, obj.getClassId());
        // This is the point to perform caching

        if (hctx.equals(ContextInsensitive.get()) && frame != null) {
            return frameIndex.computeIfAbsent(allocationKey, heapObjectFromFrame);
        }


        if (frame == null)
            return new DynamicNormalHeapObject(DumpParsingUtil.UNKNOWN_LINE, UNKNOWN, obj.getClassName(), hctx.getRepresentation());

        return heapObjectFromFrame.apply(allocationKey);
    }

    /**
     * The text of a String from its value array: char[] on JDK 8; byte[] on JDK 9+ with coder 0 (Latin-1, one byte
     * per char) or coder 1 (UTF-16, two bytes per char in the dumping JVM's byte order). Null when the array was not
     * kept, or for UTF-16 when the byte order is unknown.
     */
    static String decodeString(JavaValueArray a, String coder, Boolean bigEndian) {
        if (a.getChars() != null) {
            return new String(a.getChars());
        }
        Byte[] b = a.getElements();
        if (b == null) {
            return null;
        }
        if ("1".equals(coder)) {
            if (bigEndian == null) {
                return null;
            }
            int hi = bigEndian ? 0 : 1, lo = 1 - hi;
            char[] cs = new char[b.length / 2];
            for (int i = 0; i < cs.length; i++) {
                cs[i] = (char) (((b[2 * i + hi] & 0xff) << 8) | (b[2 * i + lo] & 0xff));
            }
            return new String(cs);
        }
        char[] cs = new char[b.length];
        for (int i = 0; i < b.length; i++) {
            cs[i] = (char) (b[i] & 0xff);
        }
        return new String(cs);
    }

    private String toHex(Byte[] value) {
        StringBuilder result = new StringBuilder("{");

        boolean first = true;
        for (Byte b : value) {
            if (first) {
                result.append("0x").append(String.format("%x", b));
                first = false;
            } else {
                result.append(", 0x").append(String.format("%x", b));
            }
        }
        result.append("}");
        return result.toString();
    }

    Set<DynamicFact> getDynamicFacts() {
        return dynamicFacts;
    }


    // public facade with caching
    String getAllocationAbstraction(JavaThing obj) {
        if (obj instanceof JavaValueArray ||
                obj instanceof JavaObjectArray ||
                obj instanceof JavaObject) {
            DynamicHeapObject heapAbstraction = heapIndex.getOrDefault(obj.getId(), null);
            if (heapAbstraction != null) return heapAbstraction.getRepresentation();

            heapAbstraction = getHeapRepresentation(obj, ContextInsensitive.get());

            addFact(heapAbstraction);

            return heapAbstraction.getRepresentation();

//        } else if (obj instanceof JavaValue) {
//            return "Primitive Object";
//        } else if (obj instanceof JavaObjectRef) {
//            return "JavaObjectRef";
        } else if (obj instanceof JavaClass) {
            DynamicClassHeapObject cls = new DynamicClassHeapObject((JavaClass) obj);
            addFact(cls);
            return cls.getRepresentation();
        }
        throw new RuntimeException("Unknown: " + obj.getClass().toString());
    }

    void addFact(DynamicFact fact) {
        dynamicFacts.add(fact);
    }
}
