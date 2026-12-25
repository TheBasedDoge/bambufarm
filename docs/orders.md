# Orders

The **Orders** page lists every open Etsy and eBay order: the ones that need you, the ones ready to ship, and the ones printing. BambuFarm reads orders and tracks their prints. Buying labels and marking orders shipped stays with you, on the marketplace.

## Connect Etsy

1. Create an app at [etsy.com/developers/your-apps](https://www.etsy.com/developers/your-apps).
2. In BambuFarm, under **Settings > App settings**, enter the **API key**, **Shared secret** and **Shop ID** (the number, not the name).
3. Set the **Sign-in return address** to your farm's address followed by `/etsy-oauth-callback`, and register the same address with Etsy. It has to start with `https://`.
4. Restart the app, open **Settings > Etsy** and press **Connect to Etsy**.

If the shop ID is wrong, the page offers to look it up.

## Connect eBay

1. Get your keys at [developer.ebay.com/my/keys](https://developer.ebay.com/my/keys).
2. Under **Settings > App settings**, enter the **App ID**, **Cert ID** and **RuName**, and the marketplace, such as `EBAY_US`.
3. Restart the app, open **Settings > eBay** and press **Connect to eBay**.

## No https address?

Switch on **Finish sign-in by pasting** for that marketplace. The Windows app has it on from the start.

- For Etsy, register `https://localhost/etsy-oauth-callback` as the callback address. Nothing has to answer there. For eBay, the RuName stays as it is.
- After you allow access, the last page may fail to open. Copy its whole address and paste it into BambuFarm within a few minutes.

That address contains a one-time sign-in code, so don't share it.

## Map a listing to its files

Under **Listings > Print files**, choose the parts each listing needs. A listing can have several parts, and each variation can have its own. For each part you set:

- **the file and plate**, with one slice per printer type;
- **pieces per order**, and how many pieces one print makes;
- **filament and colour**, so the job only goes to a printer that has them loaded;
- **an AMS slot**, only if it must be a fixed one.

A slice only runs on its own printer type. P1P and P1S share one type; X1, H2D, A1 and A1 mini each have their own. A part with no slice for a type is never sent to those printers.

The colour is matched by name, not by exact shade. A slot whose colour the printer hasn't reported never matches a colour you asked for.

## Auto-queue

**Auto-Queue** on the Automation page sends new orders to the printers by itself. It's off until you switch it on.

A new order is queued only when everything about it is clear. If a listing isn't mapped, a file is missing, no printer has the filament, or the buyer asked for personalization, the whole order is left for you, with an alert that says why.

Queued jobs wait in a shared pool. Once a minute, each job goes to a printer that is free, has the right filament and has a clear bed. A job that can't be sent is tried three times, then parked with the reason. After starting a job, the app checks that the printer really is printing. If it isn't, the job goes back to the pool.

**Simulate** on the same page rehearses all of this without printing. It leaves real orders alone and switches itself off after an hour.

## When something goes wrong

- **A print fails:** the order shows the missing part in red until you queue it again. With **Auto-Requeue** on, it gets one retry, on another printer if possible.
- **An order is cancelled before it ships:** waiting jobs are removed. A print already running finishes, and the piece goes into stock.
- **You mark an order shipped too early:** an alert says which part is still printing, and nothing is removed from the queue.
- **Orders can't be read:** you get an alert after two failed attempts, and again when it works.
- **An eBay package is late:** one alert when it passes eBay's latest estimate or seven days in transit, whichever comes first. Etsy doesn't report delivery.

Each order has a **Timeline** with everything that happened to it, from arrival to shipping.

Each order shows the day to **ship by**, as Etsy or eBay gives it. Under **Settings > Alerts**, **Ship-by reminder** sends one alert per order on that day or up to three days before. It's off until you pick a day.

## Stock and the shelf planner

**Stock > On hand** counts printed pieces per part, so listings that use the same part share one count. New orders take from stock first, and only the missing pieces are printed.

**Stock > Shelf planner** prints your best sellers while the farm is idle. It's off by default, and starts in **Dry run**, which only logs what it would print. A part qualifies after 3 sales in 60 days. The planner then keeps about 5 days of sales, at most 3 pieces, and prints between 08:00 and 22:00. Orders always go first. You can change all of these numbers.

## Profit

**Reports > Profit** shows income, fees, labels, filament and printer hours per listing. Set **Filament price per kg** in the settings, or filament counts as free.

eBay reports its own fees and label costs. Etsy's order data has no fees, so they are estimated at 9.5% plus $0.45 per order, and label costs are spread evenly over its orders. You can change the estimate under **Assumptions**. Offsite Ads fees aren't included.

## Thumbnails

**Listings > Thumbnails** makes listing images, shop banners and custom sizes from product photos. Projects are saved on the farm. See the [thumbnail maker's guide](../etsystudio/README.md).
