-- What she does by putting the minecraft functions together: heading out, fishing, clearing hostiles, making, smelting, giving and waiting.
local M = {}

-- Going places: head out in a direction until something turns up.
do

local COMPASS = {north = {0, -1}, south = {0, 1}, east = {1, 0}, west = {-1, 0}}

-- seconds of walking are counted as the distance covered at about this many blocks per second
local SPEED = 5

---Head out a hop at a time, calling until_ after each hop, until it returns something or about seconds of walking are
---used up (counted as the distance covered at about 5 blocks per second). Each hop is a minecraft.walk to within 4 blocks
---of the column hop blocks further on; a hop that can't be made raises its error as it is, and so does a hop that gets
---nowhere (no_path).
---@param dir string|Pos "north", "south", "east", "west", or a Pos to head toward.
---@param opts table until_ = a function called after each hop (whatever it returns other than nil or false stops the walk and is returned); seconds = about how long to walk (default 60); hop = blocks per hop (default 16).
---@return any found What until_ returned, or nil when the time ran out first.
function M.explore(dir, opts)
  local check, seconds, hop = opts.until_, opts.seconds or 60, opts.hop or 16
  if type(check) ~= "function" then
    raise("bad_argument", "minecraft.explore needs until_ = a function to call after each hop",
        "minecraft.explore(\"north\", {until_ = function() return minecraft.find_block(\"iron_ore\") end})")
  end
  local dx, dz
  if type(dir) == "string" then
    local d = COMPASS[dir]
    if d == nil then
      raise("bad_argument", "dir is north, south, east, west or a Pos; got \"" .. dir .. "\"",
          "minecraft.explore(\"north\", opts)")
    end
    dx, dz = d[1], d[2]
  else
    local here = minecraft.self().pos
    dx, dz = dir.x - here.x, dir.z - here.z
    local len = math.sqrt(dx * dx + dz * dz)
    if len < 1 then
      raise("bad_argument", "that Pos is where you stand: there is no direction to head", nil)
    end
    dx, dz = dx / len, dz / len
  end
  local walked = 0
  while walked < seconds do
    local here = minecraft.self().pos
    minecraft.walk({x = math.floor(here.x + dx * hop), z = math.floor(here.z + dz * hop)}, 4)
    local there = minecraft.self().pos
    local moved = math.sqrt((there.x - here.x) ^ 2 + (there.z - here.z) ^ 2)
    if moved < 1 then
      raise("no_path", "can't get any further that way from " .. math.floor(here.x) .. " " .. math.floor(here.y)
          .. " " .. math.floor(here.z), nil)
    end
    walked = walked + moved / SPEED
    local found = check()
    if found then
      return found
    end
  end
  return nil
end
end

-- how many of each item you carry, by item id
local function carried()
  local counts = {}
  for _, s in ipairs(minecraft.items()) do
    counts[s.item] = (counts[s.item] or 0) + s.count
  end
  return counts
end

-- what you carry now beyond before (a carried() taken earlier), one {item, count} per item
local function gained(before)
  local out = {}
  for item, count in pairs(carried()) do
    if count > (before[item] or 0) then
      out[#out + 1] = {item = item, count = count - (before[item] or 0)}
    end
  end
  table.sort(out, function(a, b) return a.item < b.item end)
  return out
end

-- Shared plans are checkpointed by the server only after a whole batch matches the world.
do

local function bounded(value, default, cap)
  if value == nil then return default end
  if type(value) ~= "number" or value < 1 or value > cap or value % 1 ~= 0 then
    raise("bad_argument", "expected a whole number from 1 to " .. cap)
  end
  return value
end

-- For automatic trips, only approved routes may be used. Keep worn and decorated tools.
local function balance_routes(automatic)
  local rules, plain, changes = minecraft.stock_rules(), {}, {}
  for _, s in ipairs(minecraft.items()) do
    plain[s.item] = plain[s.item] or {}
    plain[s.item][s.kind] = s.count
  end
  for _, deposit in ipairs({true, false}) do
    for _, rule in ipairs(rules) do
      local count = (plain[rule.item] or {})[rule.plain_kind] or 0
      local target = rule.keep
      if automatic and rule.tool then
        target = math.max(0, target - math.max(0, rule.usable_tools - count))
      end
      if (deposit and count > target) or (not deposit and count < target) then
        if automatic then
          local p = minecraft.self().pos
          if (p.x-rule.pos.x-0.5)^2 + (p.y-rule.pos.y)^2 + (p.z-rule.pos.z-0.5)^2 > 9 then
            minecraft.walk_carefully(rule.pos, 2)
          end
        end
        local change
        if automatic then change = minecraft.supply_item(rule.item)
        else change = minecraft.balance_stock(rule.item) end
        changes[#changes + 1] = change
        if automatic and change.before + change.took - change.put ~= change.keep then
          raise("failed", "supply run stopped short for " .. change.item, "check the registered chest and pack space", change)
        end
      end
    end
  end
  return changes
end

---Balance registered plain items before work. Deposit first, then fetch food, fresh tools and supplies.
---Uses existing paths to the stores and back. A healthy used tool counts toward its target on these trips.
---@return table changes Receipts for the transfers attempted, empty if already stocked.
function M.resupply()
  local start = minecraft.self().pos
  local changes = balance_routes(true)
  if #changes > 0 then
    local here = minecraft.self().pos
    if (here.x-start.x)^2 + (here.y-start.y)^2 + (here.z-start.z)^2 > 4 then
      minecraft.walk_carefully({x=math.floor(start.x), y=math.floor(start.y), z=math.floor(start.z)}, 1)
    end
  end
  return changes
end

---Work on an existing plan in this dimension. Resume by name after a stop. Check finished before reporting completion.
---Each worker reserves a separate batch, skips cells already done and verifies the result before advancing progress.
---A failed operation leaves earlier verified batches intact. Inspect the site, fix the cause and resume by name.
---@param name string The name given to minecraft.plan_build or minecraft.plan_dig.
---@param batches? integer Maximum batches this call, 1 to 128, default 1.
---@param resupply? boolean Set true only for approved stock rules. Balance before each unfinished batch and return to work. Default false.
---@return table result Latest project status, last work receipt, and total counts deposited and withdrawn.
function M.run_project(name, batches, resupply)
  local result = {put=0, took=0}
  for _ = 1, bounded(batches, 1, 128) do
    local batch = minecraft.project_batch(name)
    result.project = batch.project
    if batch.project.finished then break end
    local ok, status = pcall(function()
      if #batch.cells > 0 and resupply then
        for _, change in ipairs(M.resupply()) do
          result.put = result.put + change.put
          result.took = result.took + change.took
        end
        -- The trip may take minutes. Check the reservation and the actual blocks again.
        batch = minecraft.project_batch(name)
      end
      if #batch.cells > 0 then
        if batch.project.kind == "build" then
          result.receipt = minecraft.fill_build(name)
        elseif batch.project.kind == "dig" then
          result.receipt = minecraft.dig(batch.cells)
        else
          raise("failed", "unknown project type")
        end
      end
      return minecraft.check_project(name)
    end)
    if not ok then
      pcall(minecraft.release_project, name)
      error(status, 0)
    end
    result.project = status
    if status.finished then break end
  end
  return result
end

---Sort and restock plain items with the saved rules here, depositing first to make room. Only registered items move.
---Inspect moved counts and any remaining gap. A failure stops further transfers. Repeating recomputes the current balance.
---@return table changes One receipt per attempted transfer, including before, keep, put and took.
function M.sort_stock()
  return balance_routes(false)
end

-- Only the owner-selected cells and animals are visited. The caller controls whether it runs again.
local function plain_item(item)
  for _, stack in ipairs(minecraft.items()) do
    if stack.item == item and stack.count > 0 then
      local kind = minecraft.plain_kind(item)
      if stack.kind == kind then return stack end
    end
  end
end

-- Empty cells need a separately approved crop. Never infer what to plant from nearby blocks.
local seeds = {
  ["minecraft:wheat"] = "minecraft:wheat_seeds",
  ["minecraft:carrots"] = "minecraft:carrot",
  ["minecraft:potatoes"] = "minecraft:potato",
  ["minecraft:beetroots"] = "minecraft:beetroot_seeds"
}

local function plant_cell(pos, name, soil, seed)
  minecraft.use_block(soil, {item = seed})
  local after = minecraft.crop_at(pos)
  if not after or after.block.name ~= name then
    raise("failed", "planting was not confirmed", nil, {pos = pos, seed = seeds[name]})
  end
end

---Harvest and replant up to sixteen designated wheat, carrot, potato or beetroot cells in one pass.
---Only named cells still matching a mature crop are eligible. Carry plain seed before starting. Stops on danger or failure.
---@param cells table Owner-approved list of Blocks, for example the result of minecraft.find_blocks.
---@return table result Counts harvested, replanted and skipped.
function M.tend_farm(cells)
  bounded(#cells, 1, 16)
  local result = {harvested = 0, replanted = 0, skipped = 0}
  for _, cell in ipairs(cells) do
    if not cell.pos or not cell.name then raise("bad_argument", "give a list of named crop blocks") end
    if #minecraft.entities("hostile", {radius = 8}) > 0 then raise("failed", "hostiles near the farm") end
    local crop = minecraft.crop_at(cell.pos)
    if crop and crop.ready and crop.block.name == cell.name and plain_item(crop.seed) then
      local pos = cell.pos
      local soil = {x = pos.x, y = pos.y - 1, z = pos.z}
      if minecraft.block(soil).name ~= "minecraft:farmland" then raise("failed", "crop no longer on farmland") end
      local dug = minecraft.dig(crop.block)
      if dug.dug ~= 1 then raise("failed", "crop was not harvested") end
      result.harvested = result.harvested + 1
      local seed = plain_item(crop.seed)
      if not seed or not minecraft.block(pos).is_air or minecraft.block(soil).name ~= "minecraft:farmland" then
        raise("failed", "harvested but could not replant; inspect the farm", nil, {pos = pos, seed = crop.seed})
      end
      plant_cell(pos, cell.name, soil, seed)
      result.replanted = result.replanted + 1
    else
      result.skipped = result.skipped + 1
    end
  end
  return result
end

---Offer plain food to selected adult animals ready to breed. This can produce offspring. Ask the owner first.
---@param animals table One to eight approved entities from minecraft.entities, each considered once.
---@return integer fed Number of interactions that consumed a feed item.
function M.feed_animals(animals)
  bounded(#animals, 1, 8)
  local fed = 0
  for _, animal in ipairs(animals) do
    if #minecraft.entities("hostile", {radius = 8}) > 0 then raise("failed", "hostiles near the animals") end
    local food = minecraft.feed_for(animal)
    local stack = food and plain_item(food)
    if stack then
      local before = minecraft.count(food)
      minecraft.use_entity(animal, {item = stack})
      if minecraft.count(food) < before then fed = fed + 1 end
    end
  end
  return fed
end

---Do one owner-approved idle round in a specific dimension. Give only one of cells, animals or stock=true.
---For cells use up to 16 named crops. Add plant=true only when also asked to sow empty cells over farmland.
---For animals use up to 8 approved entities. Feeding can breed them. Stock uses approved routes only.
---@param dimension string Full approved dimension id, for example "minecraft:overworld".
---@param chores table One of {cells=blocks, plant=true}, {animals=entities}, {stock=true}.
---@return table result Skipped reason or work receipts. No new timer is set.
function M.idle_chores(dimension, chores)
  local cells, animals = chores.cells, chores.animals
  if dimension == "" or (chores.stock ~= nil and type(chores.stock) ~= "boolean")
      or (chores.plant ~= nil and (type(chores.plant) ~= "boolean" or not cells))
      or ((cells and 1 or 0) + (animals and 1 or 0) + (chores.stock and 1 or 0) ~= 1)
      or (cells and type(cells) ~= "table") or (animals and type(animals) ~= "table") then
    raise("bad_argument", "give one approved chore and its dimension")
  end
  if cells then
    bounded(#cells, 1, 16)
    for _, cell in ipairs(cells) do
      if type(cell) ~= "table" or not seeds[cell.name] or not cell.pos then
        raise("bad_argument", "give named wheat, carrots, potatoes or beetroots and their positions")
      end
    end
  elseif animals then
    bounded(#animals, 1, 8)
  end
  local function pause_reason()
    local work = numen.tasks()
    -- The current script is itself listed as a running program.
    if work.task_id or #work.programs > 1 then return "busy" end
    if minecraft.world().dimension ~= dimension then return "different dimension" end
    local me = minecraft.self()
    if me.hp <= me.max_hp / 2 or me.hunger <= 6 then return "need rest" end
    if #minecraft.entities("hostile", {radius=8}) > 0 then return "hostiles" end
  end
  local result = {harvested=0, replanted=0, planted=0, skipped=0, fed=0}
  for _, target in ipairs(cells or animals or {true}) do
    result.stopped = pause_reason()
    if result.stopped then return result end
    if chores.stock then
      result.changes = M.resupply()
    elseif animals then
      result.fed = result.fed + M.feed_animals({target})
    else
      local pos = target.pos
      local soil = {x=pos.x, y=pos.y-1, z=pos.z}
      local below = minecraft.block(soil)
      local at = minecraft.block(pos)
      if not below.in_reach or not at.in_reach or below.name ~= "minecraft:farmland" then
        result.skipped = result.skipped + 1
      elseif chores.plant and at.is_air then
        local seed = plain_item(seeds[target.name])
        if seed then
          plant_cell(pos, target.name, soil, seed)
          result.planted = result.planted + 1
        else
          result.skipped = result.skipped + 1
        end
      elseif at.name == target.name then
        local r = M.tend_farm({target})
        result.harvested = result.harvested + r.harvested
        result.replanted = result.replanted + r.replanted
        result.skipped = result.skipped + r.skipped
      else
        result.skipped = result.skipped + 1
      end
    end
  end
  return result
end

-- A single ore per iteration. Each time, compare real inventory and the outstanding order again.
local ore_names = {
  ["minecraft:raw_iron"]="iron_ore", ["minecraft:raw_copper"]="copper_ore",
  ["minecraft:raw_gold"]="gold_ore", ["minecraft:coal"]="coal_ore"
}
local function no_danger()
  if #minecraft.entities("hostile", {radius=8}) > 0 then
    raise("failed", "hostiles nearby, inspect the area before resuming")
  end
end

local function approach(pos)
  local p = minecraft.self().pos
  if (p.x-pos.x-0.5)^2 + (p.y-pos.y)^2 + (p.z-pos.z-0.5)^2 > 9 then
    minecraft.walk_carefully(pos, 2)
    no_danger()
  end
end

local function same_step(a,b)
  return a.action == b.action and a.item == b.item and a.amount == b.amount
    and a.at.x == b.at.x and a.at.y == b.at.y and a.at.z == b.at.z
end

local function mine_one(name, phase)
  local ore = ore_names[phase.item]
  if not ore or minecraft.pack_space() < 1 then raise("failed","check material and free a slot") end
  local nearby = minecraft.find_blocks("minecraft:" .. ore, "minecraft:deepslate_" .. ore, {radius=5,count=16})
  for _, cell in ipairs(nearby) do
    local block = minecraft.block(cell.pos)
    if block.name == cell.name and block.in_reach and minecraft.sight(cell.pos).visible
        and minecraft.ore_ready(cell.pos) then
      no_danger()
      if not same_step(phase, minecraft.order_step(name)) then return end
      local before = plain_item(phase.item)
      local dug = minecraft.dig(cell)
      if dug.dug ~= 1 then raise("failed", "ore was not mined") end
      for _, drop in ipairs(dug.on_ground or {}) do
        if drop.item == phase.item then
          no_danger()
          local ok, err = pcall(minecraft.walk_carefully, drop)
          if not ok and err.kind ~= "not_found" then error(err, 0) end
        end
      end
      local after = plain_item(phase.item)
      if not after or after.count <= (before and before.count or 0) then
        raise("failed","no confirmed pickup, check the ore and backpack")
      end
      return
    end
  end
  raise("failed","no visible reachable matching ore with a usable pickaxe", "approach approved ore or prepare a tool")
end

---Resume a saved order. One step is one trip and station action, one ore or a five second wait.
---Return the latest phase. Only done with review.verified means a proven delivery. Need or changed stops here.
---@param name string Exact order name in this dimension.
---@param steps? integer Maximum steps, 1 to 128, default 1.
---@return table phase Next action, item, amount, destination and real inventory review.
function M.run_order(name, steps)
  local limit = bounded(steps, 1, 128)
  local phase = minecraft.order_step(name)
  for _ = 1, limit do
    local action = phase.action
    if action == "done" or action == "changed" or action == "need" then return phase end
    no_danger()
    if action == "wait" then
      minecraft.wait(5)
    elseif action == "mine" then
      mine_one(name, phase)
    elseif action == "supply" or action == "smelt" or action == "fuel" or action == "take"
        or action == "craft" or action == "deposit" then
      approach(phase.at)
      local current = minecraft.order_step(name)
      if not same_step(phase, current) then return current end
      if minecraft.order_station(name) <= 0 then raise("failed", "no verified transfer or craft") end
    else
      raise("failed", "unknown order action")
    end
    phase = minecraft.order_step(name)
  end
  return phase
end

---Get a usable stone or iron tool. Try a registered supply target first, then make one at the approved bench.
---@param item string Exact stone or iron tool id.
---@param at Pos Approved crafting table.
---@return string source Carried, stock or crafted.
function M.prepare_tool(item, at)
  if not string.find(item,":",1,true) then item = "minecraft:" .. item end
  if minecraft.tool_ready(item) then return "carried" end
  no_danger()
  for _, rule in ipairs(minecraft.stock_rules()) do
    if rule.item == item and rule.keep > 0 and rule.tool then
      for _, stock in ipairs(minecraft.stock_report()) do
        if stock.item == item and stock.available > 0 then
          approach(rule.pos)
          minecraft.supply_item(item)
          if minecraft.tool_ready(item) then return "stock" end
          raise("failed","check the tool store")
        end
      end
    end
  end
  approach(at)
  if minecraft.replace_tool(item, at) == 1 then return "crafted" end
  return "carried"
end

---Review ordinary armor improvements or equip up to four after approval. Recheck each slot.
---@param confirmed? boolean Set true only with owner approval.
---@return table result Options or wear receipts.
function M.upgrade_armor(confirmed)
  if confirmed ~= true then return minecraft.armor_options() end
  local result = {}
  for _ = 1,4 do
    no_danger()
    local option = minecraft.armor_options()[1]
    if not option then break end
    result[#result+1] = minecraft.wear({item=option.item,kind=option.kind})
  end
  return result
end

---Plan only. Road and lights use one horizontal plane. Wall is an inclusive perimeter at each height.
---Farm marks crop positions above soil and separate water channels. Review terrain and prepare farmland manually.
---@param kind string road, wall, lights or farm.
---@param a Pos First corner. For farms the y coordinate is ground level.
---@param b Pos Opposite corner, inclusive.
---@param block? string Road or wall material, or a farm crop id. Defaults to cobblestone or wheat.
---@return table layout Planned cells and separate lists of soil and water positions. No blocks change.
function M.site_layout(kind, a, b, block)
  if kind ~= "road" and kind ~= "wall" and kind ~= "lights" and kind ~= "farm" then
    raise("bad_argument","expected road, wall, lights or farm")
  end
  for _, pos in ipairs({a,b}) do
    for _, key in ipairs({"x","y","z"}) do
      local v = pos[key]
      if type(v) ~= "number" or v % 1 ~= 0 or math.abs(v) > 30000000 then
        raise("bad_argument","expected whole coordinates")
      end
    end
  end
  local x0,x1 = math.min(a.x,b.x),math.max(a.x,b.x)
  local y0,y1 = math.min(a.y,b.y),math.max(a.y,b.y)
  local z0,z1 = math.min(a.z,b.z),math.max(a.z,b.z)
  if x1-x0 >= 64 or z1-z0 >= 64 or y1-y0 >= 16 or kind ~= "wall" and y1 ~= y0 then
    raise("bad_argument","use at most 64 by 64, one plane or a wall up to 16 high")
  end
  local layout = {cells={},soil={},water={}}
  local name = block or (kind == "farm" and "wheat" or "cobblestone")
  if name == "" then raise("bad_argument","give a block id") end
  if not string.find(name,":",1,true) then name = "minecraft:" .. name end
  if kind == "farm" and not seeds[name] then raise("bad_argument","choose a supported crop") end
  local function add(list,id,x,y,z)
    if #list >= 4096 then raise("bad_argument","split the design into smaller areas") end
    list[#list+1]={name=id,pos={x=x,y=y,z=z}}
  end
  for y=y0,y1 do
    for x=x0,x1 do
      local start = x - ((x-x0) % 9)
      local channel = start + math.floor(math.min(8,x1-start)/2)
      for z=z0,z1 do
        if kind == "road" or (kind == "wall" and (x==x0 or x==x1 or z==z0 or z==z1)) then
          add(layout.cells,name,x,y,z)
        elseif kind == "lights" and (x-x0)%6 == 0 and (z-z0)%6 == 0 then
          add(layout.cells,"minecraft:torch",x,y,z)
        elseif kind == "farm" then
          if x == channel then add(layout.water,"minecraft:water",x,y,z)
          else
            add(layout.soil,"minecraft:farmland",x,y,z)
            add(layout.cells,name,x,y+1,z)
          end
        end
      end
    end
  end
  return layout
end

---On your owner's request, visit their last death site in this dimension and walk to nearby loose items.
---Loose items may belong to others. Ask first. Stop if hostiles are nearby. A vanished item is skipped.
---No teleport, automatic fighting or dropping. Check minecraft.items() afterwards before offering anything back.
---@param limit? integer Maximum item entities to approach, 1 to 32, default 8.
---@param priority? table Up to 16 preferred item ids, in order. Nearby items can be collected together.
---@return table result Site, approaches, item totals, and exact receipts for review.
function M.recover_drops(limit, priority)
  limit = bounded(limit, 8, 32)
  local ranks = {}
  if priority then
    if #priority > 16 then raise("bad_argument","at most 16 priority items") end
    for i,id in ipairs(priority) do
      if type(id) ~= "string" or id == "" then raise("bad_argument","give priority item ids") end
      if not string.find(id,":",1,true) then id = "minecraft:" .. id end
      ranks[id] = i
    end
  end
  local site = minecraft.owner_death_site()
  if not site then raise("not_found", "no recorded death site") end
  if not site.here then raise("failed", "the death site is in " .. site.dimension) end
  local function stop_if_unsafe()
    local current = minecraft.owner_death_site()
    local pos = site.pos
    if not current or not current.here or current.dimension ~= site.dimension
        or current.pos.x ~= pos.x or current.pos.y ~= pos.y or current.pos.z ~= pos.z then
      raise("failed", "the last death location changed")
    end
    if #minecraft.entities("hostile", {radius = 8}) > 0 then
      raise("failed", "hostiles nearby, inspect the area before continuing")
    end
  end
  stop_if_unsafe()
  if minecraft.pack_space() == 0 then raise("failed","free backpack space before recovery") end
  local before = carried()
  local start = minecraft.begin_recovery()
  if start.dimension ~= site.dimension or start.pos.x ~= site.pos.x or start.pos.y ~= site.pos.y
      or start.pos.z ~= site.pos.z then raise("failed","death site changed before departure") end
  minecraft.walk_carefully(site.pos, 2)
  stop_if_unsafe()
  local attempted = 0
  local drops = minecraft.entities("item", {radius = 10})
  if priority then
    local order = {}
    for i,drop in ipairs(drops) do order[drop] = i end
    table.sort(drops, function(a,b)
      local x,y = ranks[a.item] or 17, ranks[b.item] or 17
      if x == y then return order[a] < order[b] end
      return x < y
    end)
  end
  for _, drop in ipairs(drops) do
    if attempted >= limit or minecraft.pack_space() == 0 then break end
    local dx, dy, dz = drop.pos.x - site.pos.x, drop.pos.y - site.pos.y, drop.pos.z - site.pos.z
    if dx * dx + dy * dy + dz * dz <= 64 then
      stop_if_unsafe()
      attempted = attempted + 1
      local ok, err = pcall(minecraft.walk_carefully, drop)
      if not ok and err.kind ~= "not_found" then error(err, 0) end
    end
  end
  stop_if_unsafe()
  local report = minecraft.finish_recovery()
  return {site = site, attempted = attempted, gained = gained(before), report = report}
end
end

-- Fishing: cast a rod and reel in what bites.
do

-- your own line: the bobber that is yours, in full (as minecraft.entity returns it; only a bobber has bite); nil when no line is out
local function own_line()
  for _, e in ipairs(minecraft.entities({radius = 33})) do
    if e.owner == "you" then
      local seen = minecraft.entity(e)
      if seen.bite ~= nil then
        return seen
      end
    end
  end
end

---Catch one thing with a fishing rod, from where you stand: right-click the water cell with the rod to cast
---(minecraft.use_block), watch the bobber (minecraft.watch, its in_water and bite) until it lies in water and then
---until a fish bites, reel in at the bite (minecraft.use_item) and return what came into your pack. One cast per call; a
---line of yours still out from before is reeled in first. It does not pick where to stand or which water: stand with
---the water cell within reach (about 4 blocks) and a clear line to it, since a click on a cell out of reach walks you
---up to it, into the water when that is the way. A bobber that does not come to rest in water within 5 seconds (it
---landed on the shore, hit a block, or caught on an entity) raises failed; no bite within opts.timeout seconds
---(default 90) raises timeout; both reel the line in first. A catch that did not reach you is not in the result: it
---lies where it landed, where minecraft.entities("item") lists it and minecraft.walk(item) picks it up. A stop
---while it waits ends the program with the line still out; it shows around you as a fishing bobber of yours until you
---reel it in (minecraft.use_item) or put the rod away.
---@param water Pos|Block The water cell to cast at.
---@param opts? {item?: string, timeout?: number} item = the rod to cast with (default minecraft:fishing_rod); timeout = how long to wait for a bite, in seconds (default 90).
---@return {item: string, count: integer}[] caught
function M.fish(water, opts)
  opts = opts or {}
  local rod = opts.item or "minecraft:fishing_rod"
  local patience = opts.timeout or 90
  if own_line() then
    minecraft.use_item({item = rod})
  end
  local before = carried()
  minecraft.use_block(water, {item = rod})
  local bobber = own_line()
  if not bobber then
    raise("failed", "the click cast no line", "minecraft.fish takes a water cell within reach and a fishing rod you carry")
  end
  -- watch the bobber until its line is as wanted, for seconds at most; the bobber as it is then
  local function watch(wanted, seconds)
    local ok, seen = pcall(minecraft.watch, bobber, wanted, {timeout = seconds})
    if not ok and seen.kind == "not_found" then
      raise("failed", "the line is gone: the game takes the bobber in once you no longer hold the rod or are over 32 "
          .. "blocks from it")
    elseif not ok then
      error(seen, 0)
    end
    return seen
  end
  local function reel_in_and_raise(kind, message, hint)
    minecraft.use_item({item = rod})
    raise(kind, message, hint)
  end
  local line = watch({in_water = true}, 5)
  if line.hooked then
    reel_in_and_raise("failed", "the bobber caught on " .. line.hooked .. " instead of coming to rest in water",
        "cast again, clear of it")
  end
  if not line.in_water then
    reel_in_and_raise("failed", "the bobber did not come to rest in water",
        "cast at a water cell within reach, with nothing between you and it")
  end
  line = watch({bite = true}, patience)
  if not line.bite then
    reel_in_and_raise("timeout", "no bite in " .. patience .. " seconds")
  end
  minecraft.use_item({item = rod})
  -- the catch flies from the bobber to you: look for it in your pack for up to 3 seconds
  local caught = gained(before)
  for _ = 1, 6 do
    if #caught > 0 then
      break
    end
    minecraft.wait(0.5)
    caught = gained(before)
  end
  return caught
end
end

-- Clearing hostiles: fight the hostile mobs around you one at a time.
do

---Attack every hostile mob within radius blocks of you, nearest first, one minecraft.attack each, until none is left.
---One that is gone before the fight starts (not_found: it died or despawned since the scan) is skipped; any other
---failure of a fight (it got away, you could not reach it) raises that error as it is.
---@param radius? integer How far to look, default 16.
---@return integer fights How many fights it started.
function M.clear_hostiles(radius)
  radius = radius or 16
  local fights = 0
  local gone = {}
  while true do
    local foe = nil
    for _, e in ipairs(minecraft.entities("hostile", {radius = radius})) do
      if not gone[e.id] then
        foe = e
        break
      end
    end
    if foe == nil then
      return fights
    end
    local ok, err = pcall(minecraft.attack, foe)
    if ok then
      fights = fights + 1
    elseif err.kind == "not_found" then
      gone[foe.id] = true
    else
      error(err, 0)
    end
  end
end
end

-- Making, smelting and giving: the inv functions put together with walks, crafting tables and furnaces.
do

local function id(item)
  return item:find(":") and item or "minecraft:" .. item
end

-- a free cell beside you to put a block down on: air, with something solid under it
local function beside()
  local me = minecraft.self().pos
  local x, y, z = math.floor(me.x), math.floor(me.y), math.floor(me.z)
  for _, d in ipairs({{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {-1, 1}, {1, -1}, {-1, -1}}) do
    local cell = {x = x + d[1], y = y, z = z + d[2]}
    if minecraft.block(cell).is_air and minecraft.block({x = cell.x, y = y - 1, z = cell.z}).is_solid then
      return cell
    end
  end
  raise("failed", "no free cell beside you to put a crafting table down on", "step onto open ground and try again")
end

-- the cell of a crafting table to craft at: the nearest within 16 blocks, or one you carry put down beside you
local function table_cell()
  local found = minecraft.find_block("minecraft:crafting_table", {radius = 16})
  if found then
    return found
  end
  if minecraft.count("minecraft:crafting_table") == 0 then
    raise("not_found", "no crafting table within 16 blocks and none in your pack",
        "minecraft.make(\"minecraft:crafting_table\") makes one from 4 planks")
  end
  local cell = beside()
  minecraft.build({{name = "minecraft:crafting_table", pos = cell}})
  return cell
end

---Make count of item (default 1): pick a crafting recipe you have the materials for (minecraft.recipes), and craft it
---with minecraft.craft until there are enough. A 2x2 recipe crafts in your own grid; a 3x3 one at the nearest crafting
---table within 16 blocks (minecraft.craft walks to it), else at one you carry put down beside you. Short of materials
---for every recipe raises no_material with the shortfall of the nearest one (err.data.missing); no crafting recipe at
---all raises not_found. A craft that fails raises its error as it is.
---@param item string
---@param count? integer
---@return integer made How many it made.
function M.make(item, count)
  item = id(item)
  count = count or 1
  local recipe, closest = nil, nil
  for _, r in ipairs(minecraft.recipes(item).recipes) do
    if r.category == "minecraft:crafting" and r.grid > 0 then
      if not r.missing then
        recipe = r
        break
      end
      if not closest or #r.missing < #closest.missing then
        closest = r
      end
    end
  end
  if not recipe then
    if closest then
      raise("no_material", "not enough materials for " .. item .. " — missing: " .. table.concat(closest.missing, ", "),
          nil, {missing = closest.missing})
    end
    raise("not_found", "no crafting recipe makes " .. item, "minecraft.recipes(\"" .. item .. "\") shows how it is made")
  end
  local at = recipe.grid == 3 and table_cell() or nil
  local made = 0
  while made < count do
    made = made + minecraft.craft(recipe.id, {count = count - made, at = at}).crafted
  end
  return made
end

---Smelt count of item (all you carry by default) in a furnace, blast furnace or smoker: put the item in
---(minecraft.furnace_input) and opts.fuel (minecraft.furnace_fuel, default minecraft:coal, one per 8 items), then stand by and
---take out what is cooked every 2 seconds (minecraft.furnace_take) until count items have come out. It stops waiting when
---nothing new has come out for opts.patience seconds (default 15): the fuel ran out or the item does not cook.
---@param furnace Pos|Block
---@param item string
---@param count? integer
---@param opts? {fuel?: string, patience?: number}
---@return integer took How many items it took out.
function M.smelt(furnace, item, count, opts)
  item = id(item)
  opts = opts or {}
  count = count or minecraft.count(item)
  if count == 0 then
    raise("no_material", "you carry no " .. item .. " to smelt")
  end
  count = minecraft.furnace_input(furnace, item, count)
  minecraft.furnace_fuel(furnace, id(opts.fuel or "minecraft:coal"), math.ceil(count / 8))
  local took, idle = 0, 0
  while took < count and idle < (opts.patience or 15) do
    minecraft.wait(2)
    local got = 0
    for _, s in ipairs(minecraft.furnace_take(furnace)) do
      got = got + s.count
    end
    took = took + got
    idle = got > 0 and 0 or idle + 2
  end
  return took
end

---Give count of item (all you carry by default) to a player or another entity: walk within 2 blocks of them
---(minecraft.walk with a distance of 2) and drop it there for them to pick up.
---@param target Entity|Pos Who gets it (an Entity from minecraft.entities, or where they stand).
---@param item string
---@param count? integer
---@return integer dropped How many it dropped.
function M.give(target, item, count)
  minecraft.walk(target.pos or target, 2)
  if count then
    return minecraft.drop(id(item), {count = count}).dropped
  end
  return minecraft.drop(id(item)).dropped
end
end

-- Waiting for something to come true: look, and if it is not there yet, minecraft.wait a little and look again.
do

---Wait until ready() returns true, checking every opts.every seconds (default 1). Raises timeout after opts.timeout
---seconds (default 60) without it; a stopped wait raises interrupted, as minecraft.wait does. Returns the seconds it
---took.
---@param ready fun(): boolean
---@param opts? {every?: number, timeout?: number}
---@return number
function M.wait_until(ready, opts)
  opts = opts or {}
  local every, timeout, waited = opts.every or 1, opts.timeout or 60, 0
  while not ready() do
    if waited >= timeout then
      raise("timeout", "still not ready after " .. waited .. " seconds")
    end
    waited = waited + minecraft.wait(every)
  end
  return waited
end
end

return M
