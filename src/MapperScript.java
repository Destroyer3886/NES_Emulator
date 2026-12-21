import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

//Compiler for the cartridge description files in res/Mappers (see res/Mappers/README.md for the language).
//A file is compiled straight into a tree of small closure objects bound to one MapperScripted instance:
//registers live in that mapper's int array, memory chips are its byte arrays, and every event handler
//("on cpu_write ...") becomes a Func the mapper calls from the matching bus access. Everything is a 32-bit int.
final class MapperScript {
    static final class ScriptError extends RuntimeException {
        ScriptError(String message) { super(message); }
    }

    //Statement completion signals
    static final int NORMAL = 0, BRK = 1, CONT = 2, RET = 3;
    //Handler results: a byte value, OPEN_BUS, or MAPPED = "no opinion, use whatever memory is mapped there"
    static final int OPEN_BUS = -1, MAPPED = -2;

    abstract static class E {
        abstract int ev(int[] f);
        boolean isConst() { return false; }
    }
    abstract static class S { abstract int ex(int[] f); }

    static final class Const extends E {
        final int v;
        Const(int v) { this.v = v; }
        @Override int ev(int[] f) { return v; }
        @Override boolean isConst() { return true; }
    }

    static final class Func {
        String name;
        int nparams, nlocals, line;
        S body;
        int[] frame = new int[2];
        boolean active, defined;
    }

    static final class Handler {
        String event;
        int lo, hi;
        Func fn;
    }

    //A memory chip on the board. data is swapped in place when the real array turns up (the console's
    //nametable RAM), so compiled code always goes through the field.
    static final class Chip {
        final String name;
        final boolean rom;
        byte[] data;
        int mask; //length - 1 when the length is a power of two, else -1
        Chip(String name, boolean rom, byte[] data) { this.name = name; this.rom = rom; set(data); }
        void set(byte[] d) {
            data = d;
            mask = d.length > 0 && (d.length & (d.length - 1)) == 0 ? d.length - 1 : -1;
        }
        //Address lines beyond the chip's size don't exist, so indexes wrap
        int index(int i) { return mask >= 0 ? i & mask : Math.floorMod(i, data.length); }
        int get(int i) { return data.length == 0 ? 0 : data[index(i)] & 0xFF; }
    }

    //What the file's header lines declared
    static final class Program {
        final List<Integer> mapperIds = new ArrayList<>();
        String name;
        int prgRamDefault = 0, chrRamDefault = 8192;
        final List<Handler> handlers = new ArrayList<>();
    }

    //---- lexer ----------------------------------------------------------------------
    private static final int T_EOF = 0, T_NUM = 1, T_ID = 2, T_STR = 3, T_OP = 4;
    private static final String[] OPS = {">>>=", "<<=", ">>=", ">>>", "..", "<<", ">>", "<=", ">=", "==", "!=", "&&", "||",
            "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "++", "--"};

    private static final class Tok {
        int type, value, line;
        String text;
    }

    private final String src;
    private final String fileName;
    private final MapperScripted m;
    private final List<Tok> toks = new ArrayList<>();
    private int pos = 0;

    private ScriptError err(int line, String msg) { return new ScriptError(fileName + " line " + line + ": " + msg); }
    private ScriptError err(String msg) { return err(peek().line, msg); }

    private void lex() {
        int i = 0, line = 1, n = src.length();
        boolean prevValue = false; //last token was an operand: tells a binary literal from the % operator
        while (i < n) {
            char c = src.charAt(i);
            if (c == '\n') { line++; i++; continue; }
            if (Character.isWhitespace(c) || c == '﻿') { i++; continue; }
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') { while (i < n && src.charAt(i) != '\n') i++; continue; }
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                int end = src.indexOf("*/", i + 2);
                if (end < 0) throw err(line, "unterminated /* comment");
                for (int k = i; k < end; k++) if (src.charAt(k) == '\n') line++;
                i = end + 2;
                continue;
            }
            Tok t = new Tok();
            t.line = line;
            if (c == '"') {
                int end = src.indexOf('"', i + 1);
                if (end < 0 || src.substring(i, end).indexOf('\n') >= 0) throw err(line, "unterminated string");
                t.type = T_STR; t.text = src.substring(i + 1, end);
                i = end + 1;
                prevValue = true;
            } else if (Character.isDigit(c) || (c == '$' && i + 1 < n && isHex(src.charAt(i + 1)))
                    || (c == '%' && !prevValue && i + 1 < n && (src.charAt(i + 1) == '0' || src.charAt(i + 1) == '1'))) {
                int radix = 10, start = i;
                if (c == '$') { radix = 16; start = ++i; }
                else if (c == '%') { radix = 2; start = ++i; }
                else if (c == '0' && i + 1 < n && (src.charAt(i + 1) == 'x' || src.charAt(i + 1) == 'X')) { radix = 16; i += 2; start = i; }
                while (i < n && (Character.digit(src.charAt(i), radix) >= 0 || src.charAt(i) == '_')) i++;
                long v;
                try { v = Long.parseLong(src.substring(start, i).replace("_", ""), radix); }
                catch (NumberFormatException e) { throw err(line, "bad number"); }
                if (radix == 10 && i < n && (src.charAt(i) == 'K' || src.charAt(i) == 'M')
                        && !(i + 1 < n && Character.isLetterOrDigit(src.charAt(i + 1)))) {
                    v *= src.charAt(i) == 'K' ? 1024 : 1024 * 1024;
                    i++;
                }
                t.type = T_NUM; t.value = (int) v; t.text = src.substring(start, i);
                prevValue = true;
            } else if (Character.isLetter(c) || c == '_') {
                int start = i;
                while (i < n && (Character.isLetterOrDigit(src.charAt(i)) || src.charAt(i) == '_')) i++;
                t.type = T_ID; t.text = src.substring(start, i);
                prevValue = true;
            } else {
                String op = null;
                for (String o : OPS) if (src.startsWith(o, i)) { op = o; break; }
                if (op == null) {
                    if ("+-*/%&|^~!<>=?:;,()[]{}".indexOf(c) < 0) throw err(line, "unexpected character '" + c + "'");
                    op = String.valueOf(c);
                }
                t.type = T_OP; t.text = op;
                i += op.length();
                prevValue = op.equals(")") || op.equals("]");
            }
            toks.add(t);
        }
        Tok eof = new Tok();
        eof.type = T_EOF; eof.text = "end of file"; eof.line = line;
        toks.add(eof);
    }

    private static boolean isHex(char c) { return Character.digit(c, 16) >= 0; }

    private Tok peek() { return toks.get(pos); }
    private Tok next() { Tok t = toks.get(pos); if (t.type != T_EOF) pos++; return t; }
    private boolean isOp(String s) { Tok t = peek(); return t.type == T_OP && t.text.equals(s); }
    private boolean isWord(String s) { Tok t = peek(); return t.type == T_ID && t.text.equals(s); }
    private boolean acceptOp(String s) { if (isOp(s)) { pos++; return true; } return false; }
    private boolean acceptWord(String s) { if (isWord(s)) { pos++; return true; } return false; }
    private void expectOp(String s) { if (!acceptOp(s)) throw err("expected '" + s + "' but found '" + peek().text + "'"); }
    private String ident() {
        Tok t = next();
        if (t.type != T_ID) throw err(t.line, "expected a name but found '" + t.text + "'");
        return t.text;
    }

    //---- symbols --------------------------------------------------------------------
    private static final int K_CONST = 0, K_VAR = 1, K_ARRAY = 2, K_CHIP = 3;
    private static final class Sym {
        int kind, value;
        int[] array;
        Chip chip;
    }

    private final Map<String, Sym> globals = new HashMap<>();
    private final Map<String, Func> funcs = new HashMap<>();
    private final Program program = new Program();
    //Per-function compile state
    private final List<Map<String, Integer>> scopes = new ArrayList<>();
    private int localCount = 0;
    private int loopDepth = 0, breakDepth = 0;
    private boolean inHandler = false;

    private static final String[] RESERVED = {"mapper", "name", "prg_ram", "chr_ram", "ram", "const", "var", "func", "on", "if", "else",
            "while", "for", "switch", "case", "default", "return", "break", "continue"};

    private void defineGlobal(String name, Sym s, int line) {
        for (String r : RESERVED) if (r.equals(name) && s.kind != K_CHIP) throw err(line, "'" + name + "' is a reserved word");
        if (globals.containsKey(name) || funcs.containsKey(name) && funcs.get(name).defined) throw err(line, "'" + name + "' is already defined");
        globals.put(name, s);
    }
    private void constant(String name, int v) {
        Sym s = new Sym();
        s.kind = K_CONST; s.value = v;
        globals.put(name, s);
    }

    private MapperScript(String src, String fileName, MapperScripted m) {
        this.src = src;
        this.fileName = fileName;
        this.m = m;
    }

    static Program compile(String src, String fileName, MapperScripted m) {
        MapperScript c = new MapperScript(src, fileName, m);
        c.lex();
        c.parseFile();
        return c.program;
    }

    private void parseFile() {
        constant("true", 1); constant("false", 0);
        constant("open_bus", OPEN_BUS); constant("mapped", MAPPED);
        constant("horizontal", 0); constant("vertical", 1); constant("single0", 2); constant("single1", 3); constant("four_screen", 4);
        constant("header_mirroring", m.headerMirrorCode());
        constant("mapper_id", m.cartMapperId());
        constant("submapper", m.cartSubmapper());
        constant("battery", m.cartBattery() ? 1 : 0);
        for (int i = 0; i < m.chipCount(); i++) chipSymbol(m.chip(i), i);

        if (!acceptWord("mapper")) throw err("the file must start with 'mapper <number>'");
        do { program.mapperIds.add(constExpr()); } while (acceptOp(","));
        acceptOp(";");

        while (peek().type != T_EOF) {
            Tok t = next();
            if (t.type != T_ID) throw err(t.line, "expected a declaration but found '" + t.text + "'");
            switch (t.text) {
                case "name": {
                    Tok s = next();
                    if (s.type != T_STR) throw err(s.line, "expected a quoted board name");
                    program.name = s.text;
                    break;
                }
                case "prg_ram": program.prgRamDefault = size(constExpr(), t.line); break;
                case "chr_ram": program.chrRamDefault = size(constExpr(), t.line); break;
                case "ram": {
                    String name = ident();
                    expectOp("[");
                    int len = size(constExpr(), t.line);
                    expectOp("]");
                    Sym s = new Sym();
                    s.kind = K_CHIP; s.value = m.addRam(name, len); s.chip = m.chip(s.value);
                    defineGlobal(name, s, t.line);
                    break;
                }
                case "const":
                    do {
                        String name = ident();
                        expectOp("=");
                        Sym s = new Sym();
                        s.kind = K_CONST; s.value = constExpr();
                        defineGlobal(name, s, t.line);
                    } while (acceptOp(","));
                    break;
                case "var": do { globalVar(t.line); } while (acceptOp(",")); break;
                case "func": function(t.line); break;
                case "on": handler(t.line); break;
                default: throw err(t.line, "expected a declaration (name, prg_ram, chr_ram, ram, const, var, func, on) but found '" + t.text + "'");
            }
            acceptOp(";");
        }
        for (Func f : funcs.values()) if (!f.defined) throw err(f.line, "function '" + f.name + "' is called but never defined");
    }

    private void chipSymbol(Chip chip, int id) {
        Sym s = new Sym();
        s.kind = K_CHIP; s.value = id; s.chip = chip;
        globals.put(chip.name, s);
    }

    private int size(int v, int line) {
        if (v < 0 || v > 64 * 1024 * 1024) throw err(line, "bad size " + v);
        return v;
    }

    private int constExpr() {
        int line = peek().line;
        E e = ternary();
        if (!e.isConst()) throw err(line, "this must be a constant");
        return e.ev(null);
    }

    private void globalVar(int line) {
        String name = ident();
        Sym s = new Sym();
        if (acceptOp("[")) {
            int len = constExpr();
            expectOp("]");
            if (len < 1 || len > 1 << 20) throw err(line, "bad array length " + len);
            int[] init = new int[len];
            if (acceptOp("=")) {
                if (acceptOp("{")) {
                    int i = 0;
                    if (!isOp("}")) do {
                        if (i >= len) throw err("too many values for " + name + "[" + len + "]");
                        init[i++] = constExpr();
                    } while (acceptOp(","));
                    expectOp("}");
                } else java.util.Arrays.fill(init, constExpr());
            }
            s.kind = K_ARRAY; s.array = m.addArray(name, init);
        } else {
            s.kind = K_VAR; s.value = m.addVar(name, acceptOp("=") ? constExpr() : 0);
        }
        defineGlobal(name, s, line);
    }

    //---- functions and handlers -----------------------------------------------------
    private Func funcRef(String name, int line) {
        Func f = funcs.get(name);
        if (f == null) {
            if (globals.containsKey(name)) throw err(line, "'" + name + "' is not a function");
            f = new Func();
            f.name = name; f.line = line; f.nparams = -1;
            funcs.put(name, f);
        }
        return f;
    }

    private void function(int line) {
        String name = ident();
        Func f = funcRef(name, line);
        if (f.defined) throw err(line, "function '" + name + "' is already defined");
        List<String> params = new ArrayList<>();
        expectOp("(");
        if (!isOp(")")) do { params.add(ident()); } while (acceptOp(","));
        expectOp(")");
        if (f.nparams >= 0 && f.nparams != params.size()) throw err(line, "'" + name + "' was called with " + f.nparams + " arguments but takes " + params.size());
        f.nparams = params.size();
        f.defined = true;
        inHandler = false;
        body(f, params);
    }

    private void body(Func f, List<String> params) {
        scopes.clear();
        scopes.add(new HashMap<>());
        localCount = 0;
        loopDepth = breakDepth = 0;
        for (String p : params) declareLocal(p, peek().line);
        f.body = block();
        f.nlocals = Math.max(localCount, 2);
        f.frame = new int[f.nlocals];
        scopes.clear();
    }

    private static final String[] EVENTS = {"reset", "soft_reset", "cpu_read", "cpu_write", "ppu_read", "ppu_write", "ppu_reg_write", "cpu_clock", "ppu_a12"};
    private static final String[][] EVENT_PARAMS = {{}, {}, {"addr"}, {"addr", "value"}, {"addr"}, {"addr", "value"}, {"addr", "value"}, {}, {"level"}};

    private void handler(int line) {
        String event = ident();
        int ev = -1;
        for (int i = 0; i < EVENTS.length; i++) if (EVENTS[i].equals(event)) ev = i;
        if (ev < 0) throw err(line, "unknown event '" + event + "' (events: " + String.join(", ", EVENTS) + ")");
        Handler h = new Handler();
        h.event = event;
        boolean cpu = event.startsWith("cpu_r") || event.startsWith("cpu_w"), ppu = event.equals("ppu_read") || event.equals("ppu_write");
        h.lo = 0;
        h.hi = cpu ? 0xFFFF : 0x2FFF;
        if (!isOp("(") && !isOp("{")) {
            if (!cpu && !ppu) throw err(line, "'" + event + "' takes no address range");
            h.lo = h.hi = constExpr();
            if (acceptOp("..")) h.hi = constExpr();
            if (h.lo > h.hi || h.lo < 0 || h.hi > (cpu ? 0xFFFF : 0x2FFF)) throw err(line, "bad address range");
        }
        List<String> params = new ArrayList<>();
        if (acceptOp("(")) {
            if (!isOp(")")) do { params.add(ident()); } while (acceptOp(","));
            expectOp(")");
            if (params.size() > EVENT_PARAMS[ev].length) throw err(line, "'" + event + "' provides only " + EVENT_PARAMS[ev].length + " parameter(s)");
        }
        for (int i = params.size(); i < EVENT_PARAMS[ev].length; i++) params.add(EVENT_PARAMS[ev][i]);
        h.fn = new Func();
        h.fn.name = "on " + event + (cpu || ppu ? String.format(" $%04X..$%04X", h.lo, h.hi) : "");
        h.fn.nparams = params.size();
        h.fn.defined = true;
        inHandler = true;
        body(h.fn, params);
        program.handlers.add(h);
    }

    private int declareLocal(String name, int line) {
        Map<String, Integer> scope = scopes.get(scopes.size() - 1);
        if (scope.containsKey(name)) throw err(line, "'" + name + "' is already declared here");
        scope.put(name, localCount);
        return localCount++;
    }

    private int findLocal(String name) {
        for (int i = scopes.size() - 1; i >= 0; i--) {
            Integer slot = scopes.get(i).get(name);
            if (slot != null) return slot;
        }
        return -1;
    }

    //---- statements -----------------------------------------------------------------
    private static final S NOP = new S() { @Override int ex(int[] f) { return NORMAL; } };
    private static final S BREAK = new S() { @Override int ex(int[] f) { return BRK; } };
    private static final S CONTINUE = new S() { @Override int ex(int[] f) { return CONT; } };

    private S block() {
        expectOp("{");
        scopes.add(new HashMap<>());
        List<S> list = new ArrayList<>();
        while (!isOp("}")) {
            if (peek().type == T_EOF) throw err("missing '}'");
            S s = statement();
            if (s != NOP) list.add(s);
        }
        expectOp("}");
        scopes.remove(scopes.size() - 1);
        return sequence(list);
    }

    private static S sequence(List<S> list) {
        if (list.isEmpty()) return NOP;
        if (list.size() == 1) return list.get(0);
        final S[] ss = list.toArray(new S[0]);
        if (ss.length == 2) {
            final S a = ss[0], b = ss[1];
            return new S() { @Override int ex(int[] f) { int r = a.ex(f); return r != NORMAL ? r : b.ex(f); } };
        }
        return new S() {
            @Override int ex(int[] f) {
                for (S s : ss) { int r = s.ex(f); if (r != NORMAL) return r; }
                return NORMAL;
            }
        };
    }

    private S statement() {
        Tok t = peek();
        if (t.type == T_OP) {
            if (t.text.equals("{")) return block();
            if (t.text.equals(";")) { pos++; return NOP; }
            throw err("unexpected '" + t.text + "'");
        }
        if (t.type != T_ID) throw err("unexpected '" + t.text + "'");
        final MapperScripted mm = m;
        switch (t.text) {
            case "var": {
                pos++;
                List<S> list = new ArrayList<>();
                do {
                    String name = ident();
                    E init = acceptOp("=") ? expr() : new Const(0);
                    list.add(localStore(declareLocal(name, t.line), init)); //declared after its initializer is parsed
                } while (acceptOp(","));
                expectOp(";");
                return sequence(list);
            }
            case "if": {
                pos++;
                expectOp("(");
                final E c = expr();
                expectOp(")");
                final S a = scoped();
                final S b = acceptWord("else") ? scoped() : null;
                if (b == null) return new S() { @Override int ex(int[] f) { return c.ev(f) != 0 ? a.ex(f) : NORMAL; } };
                return new S() { @Override int ex(int[] f) { return c.ev(f) != 0 ? a.ex(f) : b.ex(f); } };
            }
            case "while": {
                pos++;
                expectOp("(");
                final E c = expr();
                expectOp(")");
                loopDepth++; breakDepth++;
                final S b = scoped();
                loopDepth--; breakDepth--;
                return new S() {
                    @Override int ex(int[] f) {
                        while (c.ev(f) != 0) {
                            if (--mm.budget < 0) throw new ScriptError("a loop ran for too long");
                            int r = b.ex(f);
                            if (r == BRK) break;
                            if (r == RET) return RET;
                        }
                        return NORMAL;
                    }
                };
            }
            case "for": {
                pos++;
                expectOp("(");
                scopes.add(new HashMap<>());
                final S init = isOp(";") ? NOP : simple();
                expectOp(";");
                final E c = isOp(";") ? new Const(1) : expr();
                expectOp(";");
                final S step = isOp(")") ? NOP : assignment(false);
                expectOp(")");
                loopDepth++; breakDepth++;
                final S b = scoped();
                loopDepth--; breakDepth--;
                scopes.remove(scopes.size() - 1);
                return new S() {
                    @Override int ex(int[] f) {
                        init.ex(f);
                        while (c.ev(f) != 0) {
                            if (--mm.budget < 0) throw new ScriptError("a loop ran for too long");
                            int r = b.ex(f);
                            if (r == BRK) break;
                            if (r == RET) return RET;
                            step.ex(f);
                        }
                        return NORMAL;
                    }
                };
            }
            case "switch": pos++; return switchStatement();
            case "return": {
                pos++;
                final E v = isOp(";") ? null : expr();
                expectOp(";");
                //A bare return means "no opinion" from a handler and 0 from a function
                final int none = inHandler ? MAPPED : 0;
                if (v == null) return new S() { @Override int ex(int[] f) { mm.ret = none; return RET; } };
                return new S() { @Override int ex(int[] f) { mm.ret = v.ev(f); return RET; } };
            }
            case "break":
                pos++;
                if (breakDepth == 0) throw err(t.line, "'break' outside a loop or switch");
                expectOp(";");
                return BREAK;
            case "continue":
                pos++;
                if (loopDepth == 0) throw err(t.line, "'continue' outside a loop");
                expectOp(";");
                return CONTINUE;
            default: {
                S s = assignment(true);
                return s;
            }
        }
    }

    //A statement body with its own scope, so "if (x) var y = 1;" can't leak y
    private S scoped() {
        scopes.add(new HashMap<>());
        S s = statement();
        scopes.remove(scopes.size() - 1);
        return s;
    }

    //for-loop initializer: a 'var' declaration or an assignment; either way the ';' is left for the caller
    private S simple() {
        if (isWord("var")) {
            S s = statement(); //consumes the ';'
            pos--;
            return s;
        }
        return assignment(false);
    }

    //Assignment, ++/--, or a call used as a statement
    private S assignment(boolean semicolon) {
        Tok t = next();
        if (t.type != T_ID) throw err(t.line, "unexpected '" + t.text + "'");
        final String name = t.text;
        S result;
        if (isOp("(")) {
            final E call = call(name, t.line);
            result = new S() { @Override int ex(int[] f) { call.ev(f); return NORMAL; } };
        } else {
            E index = null;
            if (acceptOp("[")) { index = expr(); expectOp("]"); }
            Tok op = next();
            if (op.type != T_OP) throw err(op.line, "expected an assignment but found '" + op.text + "'");
            E value;
            switch (op.text) {
                case "=": value = expr(); break;
                case "++": value = binary("+", load(name, index, t.line), new Const(1), op.line); break;
                case "--": value = binary("-", load(name, index, t.line), new Const(1), op.line); break;
                case "+=": case "-=": case "*=": case "/=": case "%=": case "&=": case "|=": case "^=": case "<<=": case ">>=": case ">>>=":
                    value = binary(op.text.substring(0, op.text.length() - 1), load(name, index, t.line), expr(), op.line);
                    break;
                default: throw err(op.line, "expected an assignment but found '" + op.text + "'");
            }
            result = store(name, index, value, t.line);
        }
        if (semicolon) expectOp(";");
        return result;
    }

    private static S localStore(final int slot, final E v) {
        return new S() { @Override int ex(int[] f) { f[slot] = v.ev(f); return NORMAL; } };
    }

    private S store(String name, final E index, final E v, int line) {
        final MapperScripted mm = m;
        int slot = findLocal(name);
        if (slot >= 0) {
            if (index != null) throw err(line, "'" + name + "' is not an array");
            return localStore(slot, v);
        }
        Sym s = globals.get(name);
        if (s == null) throw err(line, "unknown variable '" + name + "'");
        switch (s.kind) {
            case K_VAR: {
                if (index != null) throw err(line, "'" + name + "' is not an array");
                final int[] g = mm.g;
                final int i = s.value;
                return new S() { @Override int ex(int[] f) { int x = v.ev(f); if (!mm.peeking) g[i] = x; return NORMAL; } };
            }
            case K_ARRAY: {
                if (index == null) throw err(line, "'" + name + "' is an array: write " + name + "[index]");
                final int[] a = s.array;
                return new S() { @Override int ex(int[] f) { int i = index.ev(f), x = v.ev(f); if (!mm.peeking) a[i] = x; return NORMAL; } };
            }
            case K_CHIP: {
                if (index == null) throw err(line, "'" + name + "' is a memory chip: write " + name + "[index]");
                final int id = s.value;
                return new S() { @Override int ex(int[] f) { int i = index.ev(f); mm.poke(id, i, v.ev(f)); return NORMAL; } };
            }
            default: throw err(line, "'" + name + "' is a constant");
        }
    }

    private E load(String name, final E index, int line) {
        final int slot = findLocal(name);
        if (slot >= 0) {
            if (index != null) throw err(line, "'" + name + "' is not an array");
            return new E() { @Override int ev(int[] f) { return f[slot]; } };
        }
        Sym s = globals.get(name);
        if (s == null) throw err(line, "unknown name '" + name + "'");
        switch (s.kind) {
            case K_CONST:
                if (index != null) throw err(line, "'" + name + "' is not an array");
                return new Const(s.value);
            case K_VAR: {
                if (index != null) throw err(line, "'" + name + "' is not an array");
                final int[] g = m.g;
                final int i = s.value;
                return new E() { @Override int ev(int[] f) { return g[i]; } };
            }
            case K_ARRAY: {
                if (index == null) throw err(line, "'" + name + "' is an array: write " + name + "[index]");
                final int[] a = s.array;
                return new E() { @Override int ev(int[] f) { return a[index.ev(f)]; } };
            }
            default: {
                if (index == null) return new Const(s.value); //a chip named on its own is its id, for map_cpu() and friends
                final Chip c = s.chip;
                return new E() { @Override int ev(int[] f) { return c.get(index.ev(f)); } };
            }
        }
    }

    private S switchStatement() {
        expectOp("(");
        final E sel = expr();
        expectOp(")");
        expectOp("{");
        List<int[]> labels = new ArrayList<>(); //{lo, hi, body}
        List<S> bodies = new ArrayList<>();
        int dflt = -1;
        breakDepth++;
        while (!isOp("}")) {
            int line = peek().line;
            int body = bodies.size();
            if (acceptWord("default")) {
                if (dflt >= 0) throw err(line, "second 'default'");
                dflt = body;
            } else if (acceptWord("case")) {
                do {
                    int lo = constExpr(), hi = lo;
                    if (acceptOp("..")) hi = constExpr();
                    if (hi < lo) throw err(line, "bad case range");
                    labels.add(new int[]{lo, hi, body});
                } while (acceptOp(","));
            } else throw err("expected 'case' or 'default'");
            expectOp(":");
            scopes.add(new HashMap<>());
            List<S> list = new ArrayList<>();
            while (!isWord("case") && !isWord("default") && !isOp("}")) {
                if (peek().type == T_EOF) throw err("missing '}'");
                list.add(statement());
            }
            scopes.remove(scopes.size() - 1);
            bodies.add(sequence(list));
        }
        breakDepth--;
        expectOp("}");
        final S[] bs = bodies.toArray(new S[0]);
        final int deflt = dflt;
        int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
        for (int[] l : labels) { min = Math.min(min, l[0]); max = Math.max(max, l[1]); }
        if (!labels.isEmpty() && (long) max - min < 16384) {
            //Dense labels (register addresses): one table lookup. Earlier labels win where ranges overlap.
            final int base = min;
            final int[] table = new int[max - min + 1];
            java.util.Arrays.fill(table, -1);
            for (int k = labels.size() - 1; k >= 0; k--) {
                int[] l = labels.get(k);
                for (int v = l[0]; v <= l[1]; v++) table[v - base] = l[2];
            }
            return new S() {
                @Override int ex(int[] f) {
                    int i = sel.ev(f) - base;
                    int b = i >= 0 && i < table.length ? table[i] : -1;
                    if (b < 0) b = deflt;
                    if (b < 0) return NORMAL;
                    int r = bs[b].ex(f);
                    return r == BRK ? NORMAL : r;
                }
            };
        }
        final int[][] ls = labels.toArray(new int[0][]);
        return new S() {
            @Override int ex(int[] f) {
                int v = sel.ev(f), b = deflt;
                for (int[] l : ls) if (v >= l[0] && v <= l[1]) { b = l[2]; break; }
                if (b < 0) return NORMAL;
                int r = bs[b].ex(f);
                return r == BRK ? NORMAL : r;
            }
        };
    }

    //---- expressions ----------------------------------------------------------------
    private E expr() { return ternary(); }

    private E ternary() {
        final E c = binaryLevel(0);
        if (!acceptOp("?")) return c;
        final E a = ternary();
        expectOp(":");
        final E b = ternary();
        if (c.isConst()) return c.ev(null) != 0 ? a : b;
        return new E() { @Override int ev(int[] f) { return c.ev(f) != 0 ? a.ev(f) : b.ev(f); } };
    }

    private static final String[][] LEVELS = {{"||"}, {"&&"}, {"|"}, {"^"}, {"&"}, {"==", "!="}, {"<", "<=", ">", ">="},
            {"<<", ">>", ">>>"}, {"+", "-"}, {"*", "/", "%"}};

    private E binaryLevel(int level) {
        if (level == LEVELS.length) return unary();
        E left = binaryLevel(level + 1);
        while (true) {
            Tok t = peek();
            String op = null;
            if (t.type == T_OP) for (String o : LEVELS[level]) if (o.equals(t.text)) op = o;
            if (op == null) return left;
            pos++;
            left = binary(op, left, binaryLevel(level + 1), t.line);
        }
    }

    private E binary(String op, final E a, final E b, int line) {
        E e;
        switch (op) {
            case "+": e = new E() { @Override int ev(int[] f) { return a.ev(f) + b.ev(f); } }; break;
            case "-": e = new E() { @Override int ev(int[] f) { return a.ev(f) - b.ev(f); } }; break;
            case "*": e = new E() { @Override int ev(int[] f) { return a.ev(f) * b.ev(f); } }; break;
            //Dividing by zero gives 0 rather than stopping the emulator
            case "/": e = new E() { @Override int ev(int[] f) { int x = a.ev(f), y = b.ev(f); return y == 0 ? 0 : x / y; } }; break;
            case "%": e = new E() { @Override int ev(int[] f) { int x = a.ev(f), y = b.ev(f); return y == 0 ? 0 : x % y; } }; break;
            case "&": e = new E() { @Override int ev(int[] f) { return a.ev(f) & b.ev(f); } }; break;
            case "|": e = new E() { @Override int ev(int[] f) { return a.ev(f) | b.ev(f); } }; break;
            case "^": e = new E() { @Override int ev(int[] f) { return a.ev(f) ^ b.ev(f); } }; break;
            case "<<": e = new E() { @Override int ev(int[] f) { return a.ev(f) << b.ev(f); } }; break;
            case ">>": e = new E() { @Override int ev(int[] f) { return a.ev(f) >> b.ev(f); } }; break;
            case ">>>": e = new E() { @Override int ev(int[] f) { return a.ev(f) >>> b.ev(f); } }; break;
            case "==": e = new E() { @Override int ev(int[] f) { return a.ev(f) == b.ev(f) ? 1 : 0; } }; break;
            case "!=": e = new E() { @Override int ev(int[] f) { return a.ev(f) != b.ev(f) ? 1 : 0; } }; break;
            case "<": e = new E() { @Override int ev(int[] f) { return a.ev(f) < b.ev(f) ? 1 : 0; } }; break;
            case "<=": e = new E() { @Override int ev(int[] f) { return a.ev(f) <= b.ev(f) ? 1 : 0; } }; break;
            case ">": e = new E() { @Override int ev(int[] f) { return a.ev(f) > b.ev(f) ? 1 : 0; } }; break;
            case ">=": e = new E() { @Override int ev(int[] f) { return a.ev(f) >= b.ev(f) ? 1 : 0; } }; break;
            case "&&": e = new E() { @Override int ev(int[] f) { return a.ev(f) != 0 && b.ev(f) != 0 ? 1 : 0; } }; break;
            case "||": e = new E() { @Override int ev(int[] f) { return a.ev(f) != 0 || b.ev(f) != 0 ? 1 : 0; } }; break;
            default: throw err(line, "unknown operator '" + op + "'");
        }
        return a.isConst() && b.isConst() ? new Const(e.ev(null)) : e;
    }

    private E unary() {
        Tok t = peek();
        if (t.type == T_OP) {
            switch (t.text) {
                case "-": { pos++; final E a = unary(); return fold(new E() { @Override int ev(int[] f) { return -a.ev(f); } }, a); }
                case "~": { pos++; final E a = unary(); return fold(new E() { @Override int ev(int[] f) { return ~a.ev(f); } }, a); }
                case "!": { pos++; final E a = unary(); return fold(new E() { @Override int ev(int[] f) { return a.ev(f) == 0 ? 1 : 0; } }, a); }
                case "+": pos++; return unary();
                case "(": { pos++; E e = expr(); expectOp(")"); return e; }
                default: throw err("unexpected '" + t.text + "'");
            }
        }
        pos++;
        if (t.type == T_NUM) return new Const(t.value);
        if (t.type != T_ID) throw err(t.line, "unexpected '" + t.text + "'");
        if (isOp("(")) return call(t.text, t.line);
        E index = null;
        if (acceptOp("[")) { index = expr(); expectOp("]"); }
        return load(t.text, index, t.line);
    }

    private static E fold(E e, E operand) { return operand.isConst() ? new Const(e.ev(null)) : e; }

    private E call(String name, int line) {
        expectOp("(");
        List<E> list = new ArrayList<>();
        String text = null;
        if (!isOp(")")) do {
            if (peek().type == T_STR && list.isEmpty() && text == null) text = next().text;
            else list.add(expr());
        } while (acceptOp(","));
        expectOp(")");
        final E[] a = list.toArray(new E[0]);
        E b = builtin(name, a, text, line);
        if (b != null) return b;
        if (text != null) throw err(line, "only log() takes a string");
        if (findLocal(name) >= 0) throw err(line, "'" + name + "' is a variable, not a function");
        final Func fn = funcRef(name, line);
        if (fn.nparams < 0) fn.nparams = a.length;
        else if (fn.nparams != a.length) throw err(line, "'" + name + "' takes " + fn.nparams + " argument(s), not " + a.length);
        final MapperScripted mm = m;
        final int n = a.length;
        if (n > 4) throw err(line, "functions take at most 4 arguments");
        return new E() {
            @Override int ev(int[] f) {
                //Arguments first: evaluating one may itself call this function
                int a0 = n > 0 ? a[0].ev(f) : 0, a1 = n > 1 ? a[1].ev(f) : 0, a2 = n > 2 ? a[2].ev(f) : 0, a3 = n > 3 ? a[3].ev(f) : 0;
                boolean nested = fn.active;
                int[] nf = nested ? new int[fn.nlocals] : fn.frame;
                if (nested && --mm.budget < 0) throw new ScriptError("recursion went too deep");
                switch (n) { //deliberate fall-through
                    case 4: nf[3] = a3;
                    case 3: nf[2] = a2;
                    case 2: nf[1] = a1;
                    case 1: nf[0] = a0;
                    default: break;
                }
                fn.active = true;
                int r;
                try { r = fn.body.ex(nf); } finally { fn.active = nested; }
                return r == RET ? mm.ret : 0;
            }
        };
    }

    private void args(String name, E[] a, int min, int max, int line) {
        if (a.length < min || a.length > max)
            throw err(line, name + "() takes " + (min == max ? String.valueOf(min) : min + " to " + max) + " argument(s)");
    }

    //Calls into the emulator. Everything with a side effect is skipped while a debugger is only peeking.
    private E builtin(String name, final E[] a, final String text, int line) {
        final MapperScripted mm = m;
        switch (name) {
            case "size":
                args(name, a, 1, 1, line);
                if (!a[0].isConst()) throw err(line, "size() needs a chip name");
                return new Const(mm.chipChecked(a[0].ev(null)).data.length);
            case "map_cpu":
                args(name, a, 4, 5, line);
                return new E() { @Override int ev(int[] f) { mm.mapCpu(a[0].ev(f), a[1].ev(f), a[2].ev(f), a[3].ev(f), a.length > 4 ? a[4].ev(f) : -1); return 0; } };
            case "unmap_cpu":
                args(name, a, 2, 2, line);
                return new E() { @Override int ev(int[] f) { mm.mapCpu(a[0].ev(f), a[1].ev(f), -1, 0, 0); return 0; } };
            case "map_ppu":
                args(name, a, 4, 5, line);
                return new E() { @Override int ev(int[] f) { mm.mapPpu(a[0].ev(f), a[1].ev(f), a[2].ev(f), a[3].ev(f), a.length > 4 ? a[4].ev(f) : -1); return 0; } };
            case "unmap_ppu":
                args(name, a, 2, 2, line);
                return new E() { @Override int ev(int[] f) { mm.mapPpu(a[0].ev(f), a[1].ev(f), -1, 0, 0); return 0; } };
            case "mirroring":
                args(name, a, 1, 1, line);
                return new E() { @Override int ev(int[] f) { mm.scriptMirroring(a[0].ev(f)); return 0; } };
            case "irq":
                args(name, a, 1, 1, line);
                return new E() { @Override int ev(int[] f) { mm.scriptIrq(a[0].ev(f) != 0); return 0; } };
            case "audio":
                args(name, a, 1, 1, line);
                return new E() { @Override int ev(int[] f) { int v = a[0].ev(f); if (!mm.peeking) mm.audioLevel = v / 65536.0; return 0; } };
            case "peek":
                args(name, a, 2, 2, line);
                return new E() { @Override int ev(int[] f) { return mm.chipChecked(a[0].ev(f)).get(a[1].ev(f)); } };
            case "poke":
                args(name, a, 3, 3, line);
                return new E() { @Override int ev(int[] f) { mm.poke(a[0].ev(f), a[1].ev(f), a[2].ev(f)); return 0; } };
            case "fill":
                args(name, a, 4, 4, line);
                return new E() { @Override int ev(int[] f) { mm.fill(a[0].ev(f), a[1].ev(f), a[2].ev(f), a[3].ev(f)); return 0; } };
            case "cpu_mapped":
                args(name, a, 1, 1, line);
                return new E() { @Override int ev(int[] f) { return mm.cpuMapped(a[0].ev(f)); } };
            case "ppu_mapped":
                args(name, a, 1, 1, line);
                return new E() { @Override int ev(int[] f) { return mm.ppuMapped(a[0].ev(f)); } };
            case "cpu_chip":
                args(name, a, 1, 1, line);
                return new E() { @Override int ev(int[] f) { return mm.cpuChip[(a[0].ev(f) >> 8) & 0xFF]; } };
            case "cpu_offset":
                args(name, a, 1, 1, line);
                return new E() { @Override int ev(int[] f) { int x = a[0].ev(f); return mm.cpuOff[(x >> 8) & 0xFF] + (x & 0xFF); } };
            case "ppu_chip":
                args(name, a, 1, 1, line);
                return new E() { @Override int ev(int[] f) { return mm.ppuChip[((a[0].ev(f) & 0x3FFF) >> 8) % MapperScripted.PPU_PAGES]; } };
            case "ppu_offset":
                args(name, a, 1, 1, line);
                return new E() { @Override int ev(int[] f) { int x = a[0].ev(f); return mm.ppuOff[((x & 0x3FFF) >> 8) % MapperScripted.PPU_PAGES] + (x & 0xFF); } };
            case "esp_send":
                args(name, a, 2, 2, line);
                return new E() { @Override int ev(int[] f) { return mm.espSend(a[0].ev(f), a[1].ev(f)); } };
            case "esp_receive":
                args(name, a, 2, 2, line);
                return new E() { @Override int ev(int[] f) { return mm.espReceive(a[0].ev(f), a[1].ev(f)); } };
            case "esp_available":
                args(name, a, 0, 0, line);
                return new E() { @Override int ev(int[] f) { return mm.espAvailable(); } };
            case "min":
                args(name, a, 2, 2, line);
                return new E() { @Override int ev(int[] f) { return Math.min(a[0].ev(f), a[1].ev(f)); } };
            case "max":
                args(name, a, 2, 2, line);
                return new E() { @Override int ev(int[] f) { return Math.max(a[0].ev(f), a[1].ev(f)); } };
            case "log":
                if (text == null) throw err(line, "log() needs a message string first");
                return new E() {
                    @Override int ev(int[] f) {
                        if (mm.peeking) return 0;
                        StringBuilder sb = new StringBuilder(text);
                        for (E e : a) { int v = e.ev(f); sb.append(String.format(" $%X(%d)", v, v)); }
                        mm.scriptLog(sb.toString());
                        return 0;
                    }
                };
            default: return null;
        }
    }
}
