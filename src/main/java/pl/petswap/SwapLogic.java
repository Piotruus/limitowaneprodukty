package pl.petswap;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Tekstowa zamiana dwoch blokow itemow w pliku skrzyni (bez parsowania YAML, format zostaje nietkniety). */
public final class SwapLogic {

    private static final Pattern SLOT = Pattern.compile("^- slot: (\\d+)\\s*$");
    private static final Pattern INDEX = Pattern.compile("^  index: (\\d+)\\s*$");
    private static final Pattern NEED = Pattern.compile("^  needUpdate: (true|false)\\s*$");
    private static final Pattern TOP_KEY = Pattern.compile("^[A-Za-z].*");

    private static final class Block {
        int start;
        int end; // wylacznie
        int slot;
        int index = -1;
    }

    private SwapLogic() {
    }

    private static List<Block> findBlocks(List<String> lines) {
        int itemsLine = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).trim().equals("items:") && !lines.get(i).startsWith(" ")) {
                itemsLine = i;
                break;
            }
        }
        if (itemsLine < 0) {
            throw new IllegalStateException("Nie znaleziono sekcji 'items:' w pliku.");
        }
        List<Block> blocks = new ArrayList<>();
        Block cur = null;
        for (int i = itemsLine + 1; i < lines.size(); i++) {
            String line = lines.get(i);
            java.util.regex.Matcher m = SLOT.matcher(line);
            if (m.matches()) {
                if (cur != null) {
                    cur.end = i;
                    blocks.add(cur);
                }
                cur = new Block();
                cur.start = i;
                cur.slot = Integer.parseInt(m.group(1));
            } else if (cur != null && TOP_KEY.matcher(line).matches()) {
                cur.end = i;
                blocks.add(cur);
                cur = null;
                break;
            } else if (cur != null) {
                java.util.regex.Matcher im = INDEX.matcher(line);
                if (im.matches()) {
                    cur.index = Integer.parseInt(im.group(1));
                }
            }
        }
        if (cur != null) {
            cur.end = lines.size();
            blocks.add(cur);
        }
        return blocks;
    }

    private static Block find(List<Block> blocks, int slot, int page) {
        Block found = null;
        for (Block b : blocks) {
            if (b.slot == slot && b.index == page) {
                if (found != null) {
                    throw new IllegalStateException("Wiecej niz jeden item: slot " + slot + ", index " + page);
                }
                found = b;
            }
        }
        if (found == null) {
            throw new IllegalStateException("Nie znaleziono itemu: slot " + slot + ", index " + page);
        }
        return found;
    }

    private static List<String> retarget(List<String> src, int newIndex, boolean disableNeedUpdate) {
        List<String> out = new ArrayList<>(src.size());
        for (String line : src) {
            if (INDEX.matcher(line).matches()) {
                out.add("  index: " + newIndex);
            } else if (disableNeedUpdate && NEED.matcher(line).matches()) {
                out.add("  needUpdate: false");
            } else {
                out.add(line);
            }
        }
        return out;
    }

    /**
     * Przesuwa itemy o danym slocie cyklicznie miedzy stronami: item ze strony pages[i] trafia na pages[i+1],
     * a z ostatniej na pierwsza. Dla dwoch stron to zwykla zamiana. Zwraca nowa liste linii.
     */
    public static List<String> rotate(List<String> lines, int slot, List<Integer> pages, boolean disableNeedUpdate) {
        if (pages.size() < 2) {
            throw new IllegalArgumentException("Potrzeba co najmniej 2 stron w 'pages'.");
        }
        if (new java.util.HashSet<>(pages).size() != pages.size()) {
            throw new IllegalArgumentException("Numery stron w 'pages' musza byc rozne.");
        }
        List<Block> all = findBlocks(lines);
        List<Block> blocks = new ArrayList<>();
        for (int page : pages) {
            blocks.add(find(all, slot, page));
        }
        int n = blocks.size();

        // nowa tresc dla pozycji bloku i = tresc bloku i-1 (cyklicznie), z indexem pozycji i
        java.util.Map<Block, List<String>> replacement = new java.util.IdentityHashMap<>();
        for (int i = 0; i < n; i++) {
            Block target = blocks.get(i);
            Block source = blocks.get((i - 1 + n) % n);
            replacement.put(target, retarget(lines.subList(source.start, source.end), target.index, disableNeedUpdate));
        }

        List<Block> ordered = new ArrayList<>(blocks);
        ordered.sort((x, y) -> Integer.compare(x.start, y.start));

        List<String> result = new ArrayList<>(lines.size());
        int pos = 0;
        for (Block b : ordered) {
            result.addAll(lines.subList(pos, b.start));
            result.addAll(replacement.get(b));
            pos = b.end;
        }
        result.addAll(lines.subList(pos, lines.size()));
        return result;
    }
}
