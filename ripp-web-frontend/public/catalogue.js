const params = new URLSearchParams(window.location.search);
const api = "api/catalogue/rips";
const number = new Intl.NumberFormat();

function formatBytes(bytes) {
    const units = ["B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB"];
    let unit = 0;
    while (bytes >= 1024 && unit < units.length - 1) {
        bytes /= 1024;
        unit++;
    }
    return `${bytes.toLocaleString(undefined, { maximumFractionDigits: 1 })} ${units[unit]}`;
}

async function readJson(url) {
    const response = await fetch(url);
    if (!response.ok) {
        throw Object.assign(new Error("Catalogue request failed"), { status: response.status });
    }
    return response.json();
}

function showInstaller({ windowsPackageUrl }) {
    if (windowsPackageUrl === "/downloads/RIPP-Windows-x64.zip") {
        document.getElementById("windows-package").href = windowsPackageUrl;
        document.getElementById("windows-setup").hidden = false;
    }
}

async function showCatalogue() {
    document.getElementById("seed").addEventListener("click", () => {
        document.getElementById("seed-help").hidden = false;
        readJson("api/catalogue/seed").then(showInstaller).catch(() => {
            // Keep the installation guidance visible even if the catalogue is offline.
        });
    });
    const q = params.get("q")?.trim();
    if (!q) return;
    document.getElementById("search").value = q;
    document.getElementById("clear-search").hidden = false;
    const status = document.getElementById("list-status");
    status.textContent = "Searching trackers…";
    try {
        const { items, responding, enabled } = await readJson(api + "?" + new URLSearchParams({ q }));
        if (!enabled || !responding) {
            status.textContent = enabled ? "No trackers are available. Try again shortly." : "No trackers have registered yet.";
            return;
        }
        const coverage = "Results from " + responding + " of " + enabled + " trackers.";
        status.textContent = (responding < enabled ? "Partial results. " : "") + coverage;
        if (!items.length) {
            status.textContent += " No matches on responding trackers.";
            return;
        }
        const rows = document.getElementById("rips");
        for (const { trackerId, tracker, ripId, ripName, fileName, fileSize, seederCount } of items) {
            const row = rows.insertRow();
            const link = document.createElement("a");
            link.href = "rip.html?" + new URLSearchParams({ trackerId, ripId, q });
            link.textContent = ripName || fileName;
            row.insertCell().append(link);
            row.insertCell().textContent = formatBytes(fileSize);
            row.insertCell().textContent = tracker;
            row.insertCell().textContent = number.format(seederCount);
        }
        document.getElementById("results").hidden = false;
        document.getElementById("limit").hidden = false;
    } catch (error) {
        status.textContent = error.status === 400 ? "Enter a rip name, filename or rip ID." : "Search unavailable. Try again shortly.";
    }
}

async function showDetails() {
    const query = params.get("q");
    if (query) document.getElementById("back").href = `./?${new URLSearchParams({ q: query })}`;
    const trackerId = params.get("trackerId");
    const ripId = params.get("ripId");
    const status = document.getElementById("detail-status");
    if (!trackerId || !ripId) {
        status.textContent = "Choose a file from the catalogue to see its details.";
        return;
    }
    const url = `${api}/${encodeURIComponent(trackerId)}/${encodeURIComponent(ripId)}`;
    let rip;
    try {
        rip = await readJson(url);
    } catch (error) {
        status.textContent = error.status === 400 || error.status === 404
            ? "This rip could not be found on that tracker."
            : "Could not load file details. Reload to try again.";
        return;
    }

    document.getElementById("file-size").textContent = formatBytes(rip.fileSize);
    document.getElementById("chunk-size").textContent = formatBytes(rip.chunkSize);
    document.getElementById("chunk-count").textContent = number.format(rip.chunkCount);
    showInstaller(rip);
    const id = document.getElementById("rip-id");
    document.getElementById("copy").addEventListener("click", async () => {
        const copyStatus = document.getElementById("copy-status");
        try {
            await navigator.clipboard.writeText(id.value);
            copyStatus.textContent = "Rip URL copied.";
        } catch {
            id.focus();
            id.select();
            copyStatus.textContent = "Press Ctrl+C or Command+C to copy the selected rip ID.";
        }
    });

    status.hidden = true;
    const name = rip.ripName || rip.fileName;
    document.title = name + " · RIPP Catalogue";
    document.getElementById("rip-name").textContent = name;
    document.getElementById("file-name").textContent = rip.fileName;
    document.getElementById("file-name-row").hidden = name === rip.fileName;
    document.getElementById("tracker-id").textContent = rip.trackerBaseUrl;
    id.value = new URL("rip/" + rip.ripId, rip.trackerBaseUrl).href;
    const open = document.getElementById("open-in-ripp");
    open.href = "ripp://download?" + new URLSearchParams({ url: id.value });
    open.hidden = false;
    document.getElementById("handoff-help").hidden = false;
    document.getElementById("rip-content").hidden = false;
    document.getElementById("availability-status").textContent =
        number.format(rip.seederCount) + (rip.seederCount === 1 ? " seeder available" : " seeders available");
    document.getElementById("refresh").addEventListener("click", () => location.reload());
}

if (document.getElementById("catalogue")) showCatalogue();
else showDetails();
