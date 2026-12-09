# hypotenuse.py — imports a standard library module, so GraalPy loads its stdlib
import math

sides = [context['a'], context['b']]
result = {
    'hypotenuse': math.hypot(*sides),
    'squares': sum(side * side for side in sides),
}
