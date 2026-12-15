import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class Main {
    public static void main(String[] args) {
        try {
            LocalDate date = parseDate(args);
            LoanRepository repository = new JsonLoanRepository(Path.of("data", "loans.json"));
            run(repository.load(), date);
        } catch (IOException | IllegalArgumentException | DateTimeParseException error) {
            System.err.println("Ошибка: " + error.getMessage());
            System.exit(2);
        }
    }

    private static LocalDate parseDate(String[] args) {
        if (args.length == 0) {
            return LocalDate.parse("2026-10-05");
        }
        if (args.length != 2 || !"--as-of".equals(args[0])) {
            throw new IllegalArgumentException("Укажите --as-of ГГГГ-ММ-ДД");
        }
        return LocalDate.parse(args[1]);
    }

    private static void run(List<Loan> loans, LocalDate date) {
        LoanService service = new LoanService();
        List<String> expired = service.selectExpired(loans, date);
        System.out.println("РАБОТА ЛОМБАРДА — учебная модель");
        System.out.println("Дата расчета: " + date);
        System.out.println("Данные вымышленные; дневная ставка 0.1%, предел процентов 100%.");
        OpenLoan firstOpen = null;
        for (Loan loan : loans) {
            if (loan instanceof OpenLoan openLoan) {
                if (firstOpen == null) {
                    firstOpen = openLoan;
                }
                Quote quote = service.quote(loan, date);
                System.out.printf("%s: дней=%d; проценты=%s; выкуп=%s%n", loan.terms().id(),
                        quote.days(), quote.interest().toPlainString(), quote.total().toPlainString());
            } else {
                System.out.printf("%s: закрыт (%s)%n", loan.terms().id(), loan.status());
            }
        }

        System.out.println("Истек льготный срок: "
                + (expired.isEmpty() ? "нет" : String.join(", ", expired)));
        System.out.println("Список требует проверки сотрудником; автоматической продажи нет.");
        if (firstOpen != null) {
            BigDecimal payment = service.quote(firstOpen, date).total();
            ClosedLoan closed = service.redeem(firstOpen, payment, date);
            System.out.printf("Полный выкуп %s: платеж=%s; статус=%s%n",
                    closed.terms().id(), payment.toPlainString(), closed.status());
            try {
                service.redeem(closed, payment, date);
            } catch (IllegalArgumentException error) {
                System.out.println("Повторный выкуп отклонен: " + error.getMessage());
            }
        }
    }
}

record LoanTerms(String id, BigDecimal principal, BigDecimal dailyRate, BigDecimal capRatio,
                 LocalDate issued, LocalDate due, LocalDate graceUntil) {}

abstract class Loan {
    static final BigDecimal CENT = new BigDecimal("0.01");
    private final LoanTerms terms;

    Loan(LoanTerms terms) {
        if (terms.id().isBlank()) {
            throw new IllegalArgumentException("Пустой номер договора");
        }
        requireRange(terms.principal(), CENT, new BigDecimal("100000000"), "Сумма");
        if (terms.principal().stripTrailingZeros().scale() > 2) {
            throw new IllegalArgumentException("Сумма должна быть задана с точностью до копейки");
        }
        requireRange(terms.dailyRate(), BigDecimal.ZERO, CENT, "Ставка");
        requireRange(terms.capRatio(), BigDecimal.ZERO, BigDecimal.ONE, "Предел процентов");
        if (!terms.issued().isBefore(terms.due()) || !terms.due().isBefore(terms.graceUntil())) {
            throw new IllegalArgumentException("Нарушен порядок дат");
        }
        this.terms = terms;
    }

    static void requireRange(BigDecimal value, BigDecimal min, BigDecimal max, String label) {
        if (value.compareTo(min) < 0 || value.compareTo(max) > 0) {
            throw new IllegalArgumentException(label + ": недопустимое значение");
        }
    }

    final LoanTerms terms() {
        return terms;
    }

    abstract String status();
}

final class OpenLoan extends Loan {
    OpenLoan(LoanTerms terms) {
        super(terms);
    }

    @Override
    String status() {
        return "open";
    }

    boolean isPastGrace(LocalDate date) {
        return date.isAfter(terms().graceUntil());
    }

    ClosedLoan redeemedOn(LocalDate date) {
        return new ClosedLoan(terms(), "redeemed", date);
    }
}

final class ClosedLoan extends Loan {
    private final String status;
    private final LocalDate closedOn;

    ClosedLoan(LoanTerms terms, String status, LocalDate closedOn) {
        super(terms);
        if (!Set.of("redeemed", "sold").contains(status)) {
            throw new IllegalArgumentException("Неизвестный статус");
        }
        if (closedOn != null && closedOn.isBefore(terms.issued())) {
            throw new IllegalArgumentException("Дата закрытия раньше выдачи");
        }
        this.status = status;
        this.closedOn = closedOn;
    }

    @Override
    String status() {
        return status;
    }

    LocalDate closedOn() {
        return closedOn;
    }
}

record Quote(long days, BigDecimal interest, BigDecimal total) {}

final class LoanService {
    Quote quote(Loan loan, LocalDate date) {
        requireOpen(loan);
        LoanTerms terms = loan.terms();
        long days = ChronoUnit.DAYS.between(terms.issued(), date);
        if (days < 0) {
            throw new IllegalArgumentException("Дата расчета раньше выдачи");
        }
        BigDecimal accrued = terms.principal().multiply(terms.dailyRate())
                .multiply(BigDecimal.valueOf(days));
        BigDecimal limit = terms.principal().multiply(terms.capRatio());
        BigDecimal interest = accrued.min(limit).setScale(2, RoundingMode.HALF_UP);
        return new Quote(days, interest, terms.principal().add(interest));
    }

    List<String> selectExpired(List<Loan> loans, LocalDate date) {
        Set<String> seen = new HashSet<>();
        List<String> expired = new ArrayList<>();
        for (Loan loan : loans) {
            String id = loan.terms().id();
            if (!seen.add(id)) {
                throw new IllegalArgumentException("Повтор номера договора");
            }
            if (loan instanceof OpenLoan openLoan && openLoan.isPastGrace(date)) {
                expired.add(id);
            }
        }
        return expired;
    }

    ClosedLoan redeem(Loan loan, BigDecimal payment, LocalDate date) {
        Quote calculated = quote(loan, date);
        Loan.requireRange(payment, Loan.CENT, new BigDecimal("200000000"), "Платеж");
        if (payment.compareTo(calculated.total()) != 0) {
            throw new IllegalArgumentException("Для полного выкупа нужен точный платеж");
        }
        return requireOpen(loan).redeemedOn(date);
    }

    private OpenLoan requireOpen(Loan loan) {
        if (loan instanceof OpenLoan openLoan) {
            return openLoan;
        }
        throw new IllegalArgumentException("Договор уже закрыт");
    }
}

interface LoanRepository {
    List<Loan> load() throws IOException;
}

final class JsonLoanRepository implements LoanRepository {
    private final Path path;

    JsonLoanRepository(Path path) {
        this.path = path;
    }

    @Override
    public List<Loan> load() throws IOException {
        return new LoanJson(Files.readString(path)).read().stream()
                .map(this::readLoan).toList();
    }

    private Loan readLoan(Map<String, Object> row) {
        LoanTerms terms = new LoanTerms(text(row, "id"), decimal(row, "principal"),
                decimal(row, "daily_rate"), decimal(row, "cap_ratio"),
                LocalDate.parse(text(row, "issued")), LocalDate.parse(text(row, "due")),
                LocalDate.parse(text(row, "grace_until")));
        String status = text(row, "status");
        if (status.equals("open")) {
            return new OpenLoan(terms);
        }
        LocalDate closedOn = row.get("closed_on") == null
                ? null : LocalDate.parse(text(row, "closed_on"));
        return new ClosedLoan(terms, status, closedOn);
    }

    private String text(Map<String, Object> row, String key) {
        if (row.get(key) instanceof String text) {
            return text;
        }
        throw new IllegalArgumentException(key + ": требуется строка");
    }

    private BigDecimal decimal(Map<String, Object> row, String key) {
        if (row.get(key) instanceof BigDecimal number) {
            return number;
        }
        return new BigDecimal(text(row, key).strip());
    }
}

/** Reads an array of flat contract records with JSON scalar fields. */
final class LoanJson {
    private static final Pattern NUMBER =
            Pattern.compile("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?");
    private final String source;
    private int position;

    LoanJson(String source) {
        this.source = source;
    }

    List<Map<String, Object>> read() {
        expect('[');
        List<Map<String, Object>> rows = new ArrayList<>();
        if (!consume(']')) {
            do {
                rows.add(readRow());
            } while (consume(','));
            expect(']');
        }
        skipWhitespace();
        if (position != source.length()) {
            throw invalid();
        }
        return rows;
    }

    private Map<String, Object> readRow() {
        expect('{');
        Map<String, Object> fields = new LinkedHashMap<>();
        if (!consume('}')) {
            do {
                String key = readString();
                expect(':');
                if (fields.containsKey(key)) {
                    throw invalid();
                }
                fields.put(key, readValue());
            } while (consume(','));
            expect('}');
        }
        return fields;
    }

    private Object readValue() {
        skipWhitespace();
        if (position < source.length() && source.charAt(position) == '"') {
            return readString();
        }
        if (literal("null")) {
            return null;
        }
        if (literal("true")) {
            return true;
        }
        if (literal("false")) {
            return false;
        }
        Matcher match = NUMBER.matcher(source).region(position, source.length());
        if (match.lookingAt()) {
            position = match.end();
            return new BigDecimal(match.group());
        }
        throw invalid();
    }

    private String readString() {
        expect('"');
        StringBuilder result = new StringBuilder();
        while (position < source.length()) {
            char character = source.charAt(position++);
            if (character == '"') {
                return result.toString();
            }
            if (character < ' ') {
                throw invalid();
            }
            result.append(character == '\\' ? escapedCharacter() : character);
        }
        throw invalid();
    }

    private char escapedCharacter() {
        if (position == source.length()) {
            throw invalid();
        }
        return switch (source.charAt(position++)) {
            case '"', '\\', '/' -> source.charAt(position - 1);
            case 'b' -> '\b';
            case 'f' -> '\f';
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            case 'u' -> unicodeCharacter();
            default -> throw invalid();
        };
    }

    private char unicodeCharacter() {
        if (position + 4 > source.length()) {
            throw invalid();
        }
        String digits = source.substring(position, position + 4);
        if (!digits.matches("[0-9a-fA-F]{4}")) {
            throw invalid();
        }
        position += 4;
        return (char) Integer.parseInt(digits, 16);
    }

    private boolean literal(String token) {
        if (!source.startsWith(token, position)) {
            return false;
        }
        position += token.length();
        return true;
    }

    private boolean consume(char token) {
        skipWhitespace();
        if (position == source.length() || source.charAt(position) != token) {
            return false;
        }
        position++;
        return true;
    }

    private void expect(char token) {
        if (!consume(token)) {
            throw invalid();
        }
    }

    private void skipWhitespace() {
        while (position < source.length() && " \t\r\n".indexOf(source.charAt(position)) >= 0) {
            position++;
        }
    }

    private IllegalArgumentException invalid() {
        return new IllegalArgumentException("Некорректная запись JSON, позиция " + (position + 1));
    }
}
