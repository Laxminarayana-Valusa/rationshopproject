import org.openqa.selenium.*;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.interactions.Actions;
import org.openqa.selenium.support.ui.ExpectedConditions;
import org.openqa.selenium.support.ui.WebDriverWait;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public class MultiTerminalFscScraper {

    private static final int THREADS_PER_TERMINAL = 4;
    private static final String BASE_URL = "https://epds.telangana.gov.in/FoodSecurityAct";

    private static final Path SHARED_CSV_PATH = Paths.get("ALL_DISTRICTS_COMPLETE_FSC_DATA.csv");
    private static final Path FAILED_LOG_PATH = Paths.get("FAILED_SHOPS_LOG.txt");

    private static final AtomicInteger shopsScanned = new AtomicInteger(0);
    private static final AtomicInteger rowsSaved = new AtomicInteger(0);

    static class OfficeTask {
        final String districtName;
        final String officeName;

        OfficeTask(String districtName, String officeName) {
            this.districtName = districtName;
            this.officeName = officeName;
        }
    }

    public static void main(String[] args) throws Exception {
        int startIdx;
        int endIdx;

        if (args.length >= 2) {
            startIdx = Integer.parseInt(args[0]);
            endIdx = Integer.parseInt(args[1]);
        } else {
            Scanner sc = new Scanner(System.in);
            System.out.print("Enter START district index (or -1 to RETRY FAILED LOG): ");
            startIdx = sc.nextInt();
            if (startIdx == -1) {
                retryFailedLog();
                return;
            }
            System.out.print("Enter END district index (e.g., 8, 17, 25, 35): ");
            endIdx = sc.nextInt();
        }
        initializeSharedCsvIfNeeded();

        List<String> allDistricts = fetchAllDistricts();
        Collections.sort(allDistricts);

        int safeStart = Math.max(0, Math.min(startIdx, allDistricts.size()));
        int safeEnd = Math.max(safeStart, Math.min(endIdx, allDistricts.size()));
        List<String> assignedDistricts = allDistricts.subList(safeStart, safeEnd);

        System.out.println("=== TERMINAL INSTANCE STARTED ===");
        System.out.println("Total Districts on Portal: " + allDistricts.size());
        System.out.println("This Terminal Assigned [" + safeStart + " to " + safeEnd + "): " + assignedDistricts);

        if (assignedDistricts.isEmpty()) {
            System.out.println("No districts in this range. Exiting.");
            return;
        }

        long startTime = System.currentTimeMillis();

        // 1. Collect all Offices for this terminal's assigned districts
        BlockingQueue<OfficeTask> officeQueue = new LinkedBlockingQueue<>();
        ExecutorService discoveryPool = Executors.newFixedThreadPool(Math.min(4, assignedDistricts.size()));
        List<Future<?>> discoveryFutures = new ArrayList<>();

        for (String district : assignedDistricts) {
            discoveryFutures.add(discoveryPool.submit(() -> {
                WebDriver driver = createFastDriver();
                WebDriverWait wait = new WebDriverWait(driver, Duration.ofSeconds(25));
                try {
                    recoverToDistrictPage(driver, wait, district);
                    List<WebElement> officeEls = driver.findElements(By.cssSelector("td.leftOne a"));
                    for (WebElement el : officeEls) {
                        officeQueue.add(new OfficeTask(district, el.getText().trim().replaceAll("\\s+", " ")));
                    }
                    System.out.println("[Queued] " + district + " -> " + officeEls.size() + " offices");
                } catch (Exception e) {
                    System.err.println("[Discovery Error] " + district + ": " + e.getMessage());
                    appendSafeToFile(FAILED_LOG_PATH, "DISCOVERY_FAILED | " + district + " | " + e.getMessage() + "\n");
                } finally {
                    driver.quit();
                }
            }));
        }

        for (Future<?> f : discoveryFutures)
            f.get();
        discoveryPool.shutdown();

        // 2. Process all queued offices across worker threads in this terminal
        ExecutorService workerPool = Executors.newFixedThreadPool(THREADS_PER_TERMINAL);
        List<Future<?>> workerFutures = new ArrayList<>();

        for (int i = 0; i < THREADS_PER_TERMINAL; i++) {
            final int workerId = i + 1;
            workerFutures.add(workerPool.submit(() -> runWorker(workerId, officeQueue)));
        }

        for (Future<?> f : workerFutures)
            f.get();
        workerPool.shutdown();

        long elapsedSec = (System.currentTimeMillis() - startTime) / 1000;
        System.out.println("\n=== TERMINAL FINISHED IN " + (elapsedSec / 60) + "m " + (elapsedSec % 60) + "s ===");
        System.out.println("Shops Scanned by this Terminal: " + shopsScanned.get());
        System.out.println("Rows Appended to " + SHARED_CSV_PATH + ": " + rowsSaved.get());
    }

    private static void retryFailedLog() throws Exception {
        if (!Files.exists(FAILED_LOG_PATH)) {
            System.out.println("No FAILED_SHOPS_LOG.txt found. Nothing to retry!");
            return;
        }
        List<String> lines = Files.readAllLines(FAILED_LOG_PATH, StandardCharsets.UTF_8);
        Set<String> seen = new LinkedHashSet<>();
        BlockingQueue<OfficeTask> retryQueue = new LinkedBlockingQueue<>();

        for (String line : lines) {
            String[] parts = line.split("\\|");
            if (parts.length >= 3
                    && (parts[0].trim().equals("OFFICE_FAILED") || parts[0].trim().equals("SHOP_FAILED"))) {
                String dist = parts[1].trim();
                String off = parts[2].trim();
                String key = dist + "||" + off;
                if (seen.add(key)) {
                    retryQueue.add(new OfficeTask(dist, off));
                }
            }
        }

        if (retryQueue.isEmpty()) {
            System.out.println("No failed offices found in FAILED_SHOPS_LOG.txt!");
            return;
        }

        System.out.println("=== RETRYING " + retryQueue.size() + " FAILED OFFICES ===");
        // Archive old log before retrying so new failures (if any) are tracked cleanly
        Files.move(FAILED_LOG_PATH, Paths.get("FAILED_SHOPS_LOG_BACKUP.txt"), StandardCopyOption.REPLACE_EXISTING);

        ExecutorService workerPool = Executors.newFixedThreadPool(3); // 3 workers for higher server stability
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            final int workerId = i + 1;
            futures.add(workerPool.submit(() -> runWorker(workerId, retryQueue)));
        }
        for (Future<?> f : futures)
            f.get();
        workerPool.shutdown();
        System.out.println("=== RETRY FINISHED | Rows Appended: " + rowsSaved.get() + " ===");
    }

    private static void runWorker(int workerId, BlockingQueue<OfficeTask> officeQueue) {
        WebDriver driver = createFastDriver();
        WebDriverWait wait = new WebDriverWait(driver, Duration.ofSeconds(12));
        try {
            Thread.sleep(workerId * 3000L);
            while (true) {
                OfficeTask task = officeQueue.poll(5, TimeUnit.SECONDS);
                if (task == null) {
                    break; // No more tasks
                }
                System.out.println("[W" + workerId + "] Processing " + task.districtName + " -> " + task.officeName);
                boolean success = processSingleOffice(workerId, driver, wait, task);
                if (!success) {
                    System.err.println(
                            "[W" + workerId + "] Failed to process " + task.districtName + " -> " + task.officeName);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            driver.quit();
        }
    }

    private static boolean processSingleOffice(int workerId, WebDriver driver, WebDriverWait wait, OfficeTask task) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                if (driver.findElements(By.xpath("//tr//a[normalize-space()='" + escapeXpath(task.officeName) + "']"))
                        .isEmpty()) {

                    recoverToDistrictPage(driver, wait, task.districtName);
                }

                WebElement officeLink = wait.until(ExpectedConditions.elementToBeClickable(
                        By.xpath("//tr//a[normalize-space()='" + escapeXpath(task.officeName) + "']")));
                ((JavascriptExecutor) driver).executeScript("arguments[0].click();", officeLink);

                wait.until(ExpectedConditions.visibilityOfElementLocated(By.cssSelector("td.leftOne a span")));
                List<WebElement> shopSpans = driver.findElements(By.cssSelector("td.leftOne a span"));
                List<String> allShops = new ArrayList<>(shopSpans.size());
                for (WebElement sp : shopSpans) {
                    String s = sp.getText().trim();
                    if (!s.isEmpty())
                        allShops.add(s);
                }

                StringBuilder officeCsvChunk = new StringBuilder(131072);
                int officeRowCount = 0;

                for (String shopNo : allShops) {
                    boolean shopSuccess = false;

                    for (int shopTry = 1; shopTry <= 3; shopTry++) {
                        try {
                            if (driver
                                    .findElements(
                                            By.xpath("//tr//a[span[normalize-space()='" + escapeXpath(shopNo) + "']]"))
                                    .isEmpty()) {
                                recoverToOfficePage(driver, wait, task);
                            }

                            WebElement shopLink = wait.until(ExpectedConditions.elementToBeClickable(
                                    By.xpath("//tr//a[span[normalize-space()='" + escapeXpath(shopNo) + "']]")));
                            ((JavascriptExecutor) driver).executeScript("arguments[0].click();", shopLink);

                            wait.until(ExpectedConditions.visibilityOfElementLocated(
                                    By.cssSelector("div.tabletwoPr table tbody tr")));

                            @SuppressWarnings("unchecked")
                            List<List<String>> rowsData = (List<List<String>>) ((JavascriptExecutor) driver)
                                    .executeScript(
                                            "return Array.from(document.querySelectorAll('div.tabletwoPr table tbody tr')).map(tr => "
                                                    +
                                                    "  Array.from(tr.querySelectorAll('td')).map(td => td.innerText.trim().replace(/\\s+/g, ' '))"
                                                    +
                                                    ").filter(r => r.length > 1 && r[0] !== 'S.No.');");

                            for (List<String> cols : rowsData) {
                                officeCsvChunk.append(csvEscape(task.districtName)).append(',')
                                        .append(csvEscape(task.officeName)).append(',')
                                        .append(csvEscape(shopNo));
                                for (String cell : cols) {
                                    officeCsvChunk.append(',').append(csvEscape(cell));
                                }
                                officeCsvChunk.append('\n');
                            }

                            officeRowCount += rowsData.size();
                            int scanned = shopsScanned.incrementAndGet();
                            if (scanned % 100 == 0) {
                                System.out.println(
                                        "[Progress] " + scanned + " shops done | " + rowsSaved.get() + " rows saved");
                            }
                            // Click Back from Shop -> Office's Shops list
                            WebElement backBtn = wait.until(ExpectedConditions.elementToBeClickable(
                                    By.xpath(
                                            "//input[@value='Back'] | //button[normalize-space()='Back'] | //a[normalize-space()='Back']")));
                            ((JavascriptExecutor) driver).executeScript("arguments[0].click();", backBtn);

                            wait.until(
                                    ExpectedConditions.visibilityOfElementLocated(By.cssSelector("td.leftOne a span")));
                            shopSuccess = true;
                            break;

                        } catch (Exception shopEx) {
                            try {
                                recoverToOfficePage(driver, wait, task);
                            } catch (Exception ignored) {
                            }
                        }
                    }

                    if (!shopSuccess) {
                        appendSafeToFile(FAILED_LOG_PATH,
                                "SHOP_FAILED | " + task.districtName + " | " + task.officeName + " | " + shopNo + "\n");
                    }
                }

                if (officeCsvChunk.length() > 0) {
                    appendSafeToFile(SHARED_CSV_PATH, officeCsvChunk.toString());
                    rowsSaved.addAndGet(officeRowCount);
                }

                System.out.println("[W" + workerId + "] Completed " + task.districtName + " -> " + task.officeName
                        + " (" + allShops.size() + " shops, " + officeRowCount + " rows)");

                // Click Back from Office's Shops list -> District's Offices list (no home
                // reload!)
                WebElement officeBackBtn = wait.until(ExpectedConditions.elementToBeClickable(
                        By.xpath(
                                "//input[@value='Back'] | //button[normalize-space()='Back'] | //a[normalize-space()='Back']")));
                ((JavascriptExecutor) driver).executeScript("arguments[0].click();", officeBackBtn);
                wait.until(ExpectedConditions.visibilityOfElementLocated(By.cssSelector("td.leftOne a")));

                return true;

            } catch (Exception e) {
                System.err.println(
                        "[W" + workerId + "] Retry " + attempt + " on " + task.officeName + ": " + e.getMessage());
                try {
                    recoverToDistrictPage(driver, wait, task.districtName);
                } catch (Exception ignored) {
                }
            }
        }

        appendSafeToFile(FAILED_LOG_PATH,
                "OFFICE_FAILED | " + task.districtName + " | " + task.officeName + "\n");
        return false;
    }

    private static void recoverToDistrictPage(WebDriver driver, WebDriverWait wait, String districtName) {
        navigateToDistrictsTable(driver, wait);
        WebElement distLink = wait.until(ExpectedConditions.elementToBeClickable(
                By.xpath("//tr//a[normalize-space()='" + escapeXpath(districtName) + "']")));
        ((JavascriptExecutor) driver).executeScript("arguments[0].click();", distLink);
        wait.until(ExpectedConditions.visibilityOfElementLocated(By.cssSelector("td.leftOne a")));
    }

    private static void recoverToOfficePage(WebDriver driver, WebDriverWait wait, OfficeTask task) {
        recoverToDistrictPage(driver, wait, task.districtName);
        WebElement officeLink = wait.until(ExpectedConditions.elementToBeClickable(
                By.xpath("//tr//a[normalize-space()='" + escapeXpath(task.officeName) + "']")));
        ((JavascriptExecutor) driver).executeScript("arguments[0].click();", officeLink);
        wait.until(ExpectedConditions.visibilityOfElementLocated(By.cssSelector("td.leftOne a span")));
    }

    private static synchronized void appendSafeToFile(Path path, String content) {
        try (FileChannel channel = FileChannel.open(path,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
                FileLock lock = channel.lock()) {
            ByteBuffer buffer = ByteBuffer.wrap(content.getBytes(StandardCharsets.UTF_8));
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(false);
        } catch (IOException e) {
            System.err.println("File write error: " + e.getMessage());
        }
    }

    private static void initializeSharedCsvIfNeeded() {
        try (FileChannel channel = FileChannel.open(SHARED_CSV_PATH,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock lock = channel.lock()) {
            if (channel.size() == 0) {
                String header = "District,Office,ShopNumber,SNo,ReferenceNo,RationCardNo,CardTypeId,HeadOfFamily,HouseNo,Units,GasCylinders,ApprovedDate,CardPoolType\n";
                channel.write(ByteBuffer.wrap(header.getBytes(StandardCharsets.UTF_8)));
                channel.force(true);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<String> fetchAllDistricts() {
        WebDriver driver = createFastDriver();
        WebDriverWait wait = new WebDriverWait(driver, Duration.ofSeconds(25));
        List<String> districts = new ArrayList<>();
        try {
            navigateToDistrictsTable(driver, wait);
            for (WebElement el : driver.findElements(By.cssSelector("td.leftOne a"))) {
                districts.add(el.getText().trim().replaceAll("\\s+", " "));
            }
        } finally {
            driver.quit();
        }
        return districts;
    }

    private static WebElement findElementFast(WebDriver driver, By locator, int maxSeconds) {
        long endTime = System.currentTimeMillis() + (maxSeconds * 1000L);
        while (System.currentTimeMillis() < endTime) {
            List<WebElement> els = driver.findElements(locator);
            if (!els.isEmpty()) {
                return els.get(0);
            }
            try {
                Thread.sleep(250); // Poll every 250ms instead of blocking for 40s
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return null;
    }

    private static void navigateToDistrictsTable(WebDriver driver, WebDriverWait wait) {
        for (int tryNav = 1; tryNav <= 3; tryNav++) { // Reduced from 5 to 3 fast attempts
            try {
                driver.get(BASE_URL);

                // Remove modal immediately if present
                ((JavascriptExecutor) driver).executeScript(
                        "var m = document.getElementById('myModal'); if(m) m.remove(); " +
                                "document.querySelectorAll('.modal-backdrop').forEach(e => e.remove());");

                // Click 'Reports' directly from DOM (no visibility check needed)
                WebElement reportsMenu = findElementFast(driver,
                        By.xpath("//a[.//font[normalize-space()='Reports']] | //font[normalize-space()='Reports']"), 8);
                if (reportsMenu != null) {
                    ((JavascriptExecutor) driver).executeScript("arguments[0].click();", reportsMenu);
                }

                // Click 'FSC Card Status Report' directly via JS (bypasses CSS hover visibility
                // bug!)
                WebElement fscStatusReportLink = findElementFast(driver,
                        By.xpath(
                                "//div[contains(@class,'dropdown-content')]//a[normalize-space()='FSC Card Status Report']"),
                        8);
                if (fscStatusReportLink == null) {
                    throw new RuntimeException("FSC Card Status Report link not in DOM");
                }
                ((JavascriptExecutor) driver).executeScript("arguments[0].click();", fscStatusReportLink);

                // Wait for districts table rows using fast DOM check (max 10s instead of 40s)
                WebElement firstDistrict = findElementFast(driver, By.cssSelector("td.leftOne a"), 10);
                if (firstDistrict == null) {
                    throw new RuntimeException("Districts table empty");
                }
                return;
            } catch (Exception e) {
                if (tryNav == 3) {
                    throw new RuntimeException("Failed to load districts table after 3 attempts", e);
                }
                try {
                    Thread.sleep(1500L * tryNav);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static WebDriver createFastDriver() {
        ChromeOptions options = new ChromeOptions();
        options.addArguments("--headless=new", "--window-size=1920,1080", "--disable-gpu",
                "--no-sandbox", "--disable-dev-shm-usage", "--blink-settings=imagesEnabled=false");
        options.setPageLoadStrategy(PageLoadStrategy.EAGER);

        Map<String, Object> prefs = new HashMap<>();
        prefs.put("profile.managed_default_content_settings.images", 2);
        prefs.put("profile.managed_default_content_settings.stylesheets", 2);
        prefs.put("profile.managed_default_content_settings.fonts", 2);

        options.setExperimentalOption("prefs", prefs);

        return new ChromeDriver(options);
    }

    private static String csvEscape(String val) {
        if (val == null)
            return "\"\"";
        return "\"" + val.replace("\"", "\"\"") + "\"";
    }

    private static String escapeXpath(String text) {
        return text.replace("'", "\\'");
    }
}