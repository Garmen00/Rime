import random
random.seed(1)
out=[]
A=out.append
centers=[(-1000,0),(-500,0),(0,0),(500,0),(1000,0),(0,600)]
A("gamerule spawn_mobs false")
A("forceload add -520 32 24 48")
A("execute in minecraft:the_nether run forceload add -144 -32 -48 32")
for cx,cz in centers:
    A(f"forceload add {cx-32} {cz-32} {cx+32} {cz+32}")
for n,(cx,cz) in enumerate(centers):
    A(f"fill {cx-10} 200 {cz-10} {cx+10} 200 {cz+10} stone")
    A(f"fill {cx-11} 201 {cz-11} {cx+11} 203 {cz-11} glass"); A(f"fill {cx-11} 201 {cz+11} {cx+11} 203 {cz+11} glass")
    A(f"fill {cx-11} 201 {cz-11} {cx-11} 203 {cz+11} glass"); A(f"fill {cx+11} 201 {cz-11} {cx+11} 203 {cz+11} glass")
    A(f"fill {cx-10} 230 {cz-10} {cx+10} 230 {cz+10} hopper")
    A(f"fill {cx-10} 229 {cz-10} {cx+10} 229 {cz+10} furnace")
    for i in range(120):
        t=random.choice(["cow","sheep","chicken","pig","zombie","skeleton","villager","creeper","iron_golem","bee"])
        A(f"summon {t} {cx+random.randint(-9,9)} 201 {cz+random.randint(-9,9)}")
    for i in range(30):
        A(f'summon item {cx+random.randint(-9,9)} 232 {cz+random.randint(-9,9)} {{Item:{{id:"minecraft:oak_log",count:64}}}}')
    for i in range(8):
        A(f"summon tnt {cx+random.randint(-9,9)} 240 {cz+random.randint(-9,9)} {{fuse:{random.randint(100,900)}}}")
# nether portal at the first two clusters; llamas walk nowhere, so drop them straight in
for cx,cz in centers[:2]:
    A(f"fill {cx-1} 250 {cz} {cx+2} 254 {cz} obsidian")
    A(f"fill {cx} 251 {cz} {cx+1} 253 {cz} nether_portal[axis=x]")
    for i in range(5):
        A(f"summon llama {cx+0.5+(i%2)} 251 {cz+0.5}")
# --- M5: duplication rigs, piston clocks, rail line -------------------------------------------
D=lambda n: "{Items:[" + ",".join('{Slot:%db,id:"minecraft:diamond",count:64}'%i for i in range(n)) + "]}"
for cx,cz in centers:
    y=120
    A(f"fill {cx-12} {y-1} {cz-12} {cx+12} {y-1} {cz+12} stone")
    # chest -> hopper chain -> chest
    A(f"setblock {cx+9} {y} {cz-10} chest")
    for i in range(8):
        A(f"setblock {cx+1+i} {y} {cz-10} hopper[facing=east]")
    A(f"setblock {cx} {y+1} {cz-10} chest{D(27)}")
    A(f"setblock {cx} {y} {cz-10} hopper[facing=east]")
    # ten hopper rings that pass diamonds around forever
    for r in range(10):
        x=cx-10+2*r; z=cz
        A(f"setblock {x} {y} {z} hopper[facing=east]{D(2)}"); A(f"setblock {x+1} {y} {z} hopper[facing=south]{D(1)}")
        A(f"setblock {x+1} {y} {z+1} hopper[facing=west]{D(2)}"); A(f"setblock {x} {y} {z+1} hopper[facing=north]{D(1)}")
    # loose diamonds falling into a hopper over a chest
    A(f"setblock {cx} {y} {cz+8} chest"); A(f"setblock {cx} {y+1} {cz+8} hopper[facing=down]")
    for i in range(20):
        A(f'summon item {cx}.5 {y+3} {cz+8}.5 {{Item:{{id:"minecraft:diamond",count:16}}}}')
    # observer clock driving a piston
    for i in range(4):
        z=cz-6+2*i
        A(f"setblock {cx-10} {y} {z} piston[facing=up]"); A(f"setblock {cx-9} {y} {z} observer[facing=east]"); A(f"setblock {cx-8} {y} {z} observer[facing=west]")
# powered rail from the cluster at x=-500 to the one at x=0, with a chest minecart full of diamonds
A("fill -520 99 40 21 99 40 redstone_block"); A("fill -520 100 40 20 100 40 powered_rail"); A("setblock 21 100 40 stone"); A("setblock -521 100 40 stone")
A("summon chest_minecart -515 100.5 40.5 {Motion:[0.6d,0d,0d],Items:[" + ",".join('{Slot:%db,id:"minecraft:diamond",count:64}'%i for i in range(27)) + "]}")
A("rtcount")
print("\n".join(out))
